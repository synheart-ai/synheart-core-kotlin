package ai.synheart.core

import android.content.Context
import ai.synheart.core.config.ActivationManager
import ai.synheart.core.config.SynheartConfig
import ai.synheart.core.config.SynheartFeature
import ai.synheart.core.models.*
import ai.synheart.core.modules.base.ModuleManager
import ai.synheart.core.modules.capabilities.CapabilityModule
import ai.synheart.core.modules.consent.CloudConsentLogic
import ai.synheart.core.modules.consent.ConsentModule
import ai.synheart.core.modules.consent.ConsentStorage
import ai.synheart.core.modules.consent.wireKey
import org.json.JSONArray
import org.json.JSONObject
import ai.synheart.core.modules.interfaces.CapabilityLevel
import ai.synheart.core.modules.interfaces.ConsentSnapshot
import ai.synheart.core.modules.interfaces.Module
import ai.synheart.core.modules.wear.SynheartWearSourceHandler
import ai.synheart.core.modules.wear.WearModule
import ai.synheart.core.modules.phone.PhoneModule
import ai.synheart.core.modules.behavior.BehaviorModule
import ai.synheart.core.bridge.CoreRuntimeBridge
import ai.synheart.core.bridge.CoreRuntimeNative
import ai.synheart.core.bridge.DeviceAuthCallbacks
import ai.synheart.core.bridge.RuntimeCompat
import ai.synheart.core.bridge.RuntimeCompatResult
import ai.synheart.core.bridge.SynheartRuntimeException
import ai.synheart.core.config.SynheartNativeError
import ai.synheart.core.config.SynheartNativeException
import ai.synheart.core.config.SynheartMode
import ai.synheart.core.storage.SessionRecord
import ai.synheart.core.modules.interfaces.WindowType
import ai.synheart.core.modules.session.BehaviorModuleAdapter
import ai.synheart.core.modules.session.SessionModule
import ai.synheart.core.modules.session.WatchSessionModule
import ai.synheart.core.modules.session.WearModuleBiosignalAdapter
import ai.synheart.core.modules.wear.WearSample
import ai.synheart.session.SessionConfig
import ai.synheart.session.SessionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Synheart Core SDK - Main Entry Point
 *
 * This is the main entry point for the Synheart Core SDK.
 * It orchestrates all core modules and optional interpretation modules.
 *
 * Core modules:
 * - Capabilities Module (feature gating)
 * - Consent Module (permission management)
 * - Wear Module (biosignal collection)
 * - Phone Module (motion/context)
 * - Behavior Module (interaction patterns)
 * - Runtime (synheart-engine C ABI bridge for signal fusion & HSI production)
 *
 * Optional interpretation modules:
 * - Emotion (affect modeling)
 * - Focus (engagement/focus estimation)
 *
 * Example usage:
 * ```kotlin
 * // Initialize
 * Synheart.initialize(
 *     context = context,
 *     config = SynheartConfig(
 *         appId = "com.example.app",
 *         subjectId = "anon_user_123"
 *     )
 * )
 *
 * // Activate modules
 * Synheart.activate(SynheartFeature.WEAR)
 * Synheart.activate(SynheartFeature.BEHAVIOR)
 *
 * // Subscribe to HSI JSON updates from the runtime
 * Synheart.onHSIUpdate.collect { hsiJson ->
 *     SynheartLogger.log("HSI frame: $hsiJson")
 * }
 *
 * // Or use the typed projection
 * Synheart.onStateUpdate.collect { state ->
 *     SynheartLogger.log("HSI state: $state")
 * }
 * ```
 */
object Synheart {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Serializes lifecycle transitions (initialize, dispose) so concurrent
     * callers from different threads can't double-init or interleave teardown.
     * Per-method state mutations remain unguarded; this only protects the
     * coarse lifecycle phases.
     */
    private val lifecycleMutex = Mutex()

    private var coreRuntime: CoreRuntimeBridge? = null
    private val moduleManager = ModuleManager()
    private var capabilityModule: CapabilityModule? = null
    private var consentModule: ConsentModule? = null
    private var wearModule: WearModule? = null
    private var phoneModule: PhoneModule? = null
    private var behaviorModule: BehaviorModule? = null

    private var activationManager: ActivationManager? = null

    private var context: Context? = null
    private var isConfigured = false
    private var isRunning = false
    private var userId: String? = null
    private var previousConsent: ConsentSnapshot? = null

    private var currentSessionHandle: SessionHandle? = null
    private var synheartConfig: SynheartConfig? = null

    /**
     * The subject id this SDK instance is bound to — the value HSI uploads are
     * attributed under (`meta.user_id`) and the consent token is minted for.
     * Prefers the canonical subject reported by the native runtime (which may
     * derive it from `client_id` per RFC-0008); falls back to the configured
     * value before the runtime loads. Null when not configured.
     */
    val subjectId: String?
        get() = nativeSubjectIdOverride?.takeIf { it.isNotEmpty() }
            ?: synheartConfig?.subjectId ?: userId

    /**
     * Canonical subject captured from the native runtime after init and after a
     * [rebindSubjectId]. Source of truth over the immutable configured value.
     */
    @Volatile
    private var nativeSubjectIdOverride: String? = null

    /**
     * Capture the runtime's canonical subject so [subjectId] /
     * [consentTokenSubjectStale] agree with native. A null/empty value (e.g. an
     * older runtime without the symbol) leaves the override unchanged.
     */
    private fun syncSubjectFromNative() {
        val native = runCatching { coreRuntime?.runtimeSubjectId() }.getOrNull()
        if (!native.isNullOrEmpty()) nativeSubjectIdOverride = native
    }

    /**
     * Subject (`user_id` claim) of the most recently issued cloud consent token,
     * tracked so a token issued for a previous subject can be detected. Null
     * until a token is issued in this process.
     */
    @Volatile
    private var currentTokenSubject: String? = null

    private var sessionModule: SessionModule? = null
    private var activeMainSessionId: String? = null
    private var mainSessionJob: Job? = null
    private var hsiToSessionJob: Job? = null

    private val _hsiJsonFlow = MutableStateFlow<String?>(null)

    /** The currently active session, if any. */
    val currentSession: SessionHandle? get() = currentSessionHandle

    /**
     * Stream of HSI JSON updates produced by synheart-engine.
     *
     * Each emission is a raw JSON string representing one HSI frame.
     * Returns non-null values only.
     */
    val onHSIUpdate: Flow<String> = _hsiJsonFlow.asStateFlow().filterNotNull()

    /** Stream of typed [HSIState] updates. */
    val onStateUpdate: Flow<HSIState> = _hsiJsonFlow.asStateFlow().filterNotNull()
        .map { HSIState.fromJson(it, subjectId = synheartConfig?.subjectId ?: userId ?: "") }

    /** Get the current HSI state as a typed object. */
    val currentHSIState: HSIState?
        get() {
            val json = _hsiJsonFlow.value ?: return null
            return HSIState.fromJson(json, subjectId = synheartConfig?.subjectId ?: userId ?: "")
        }

    /** The raw window [currentHSIPayload] last decoded, and what it decoded to. */
    private class DecodedPayload(val raw: String, val payload: JSONObject?)

    @Volatile
    private var decodedPayload: DecodedPayload? = null

    /**
     * The latest HSI payload exactly as the runtime emitted it, decoded, or
     * null before the first window. This is what Syni's `hsi.current` takes.
     * Decoded once per window and cached; treat the object as read-only.
     */
    val currentHSIPayload: JSONObject?
        get() {
            val raw = _hsiJsonFlow.value ?: return null
            decodedPayload?.let { if (it.raw === raw) return it.payload }
            val payload = runCatching { JSONObject(raw) }.getOrNull()
            decodedPayload = DecodedPayload(raw, payload)
            return payload
        }

    /**
     * Record a single metric event for the current session.
     *
     * No-op if no session is active or the native runtime is unavailable.
     * Failures inside the runtime are silently logged — the call always
     * returns synchronously and never throws.
     *
     * @param event The metric event to record. The `kind` field determines
     *   how the runtime routes it (e.g. user-reported state, app event).
     */
    fun recordMetric(event: ai.synheart.core.models.MetricEvent) {
        val cr = coreRuntime ?: return
        try {
            val json = org.json.JSONObject().apply {
                put("name", event.name)
                put("value", event.value)
                put("timestamp_ms", event.timestampMs)
                event.tags?.let { t -> if (t.isNotEmpty()) put("tags", org.json.JSONObject(t as Map<*, *>)) }
            }.toString()
            cr.recordMetric(json)
        } catch (_: Exception) {}
    }

    /** Record a batch of metric events. Loops over the singular path. */
    fun recordMetrics(events: List<ai.synheart.core.models.MetricEvent>) {
        for (event in events) {
            recordMetric(event)
        }
    }

    /**
     * Enable/disable ambient capture: when on, the runtime forwards every
     * closed HSI window to the host's HSI callback regardless of session
     * state. When off (default), windows are forwarded only while a session
     * is active.
     */
    fun setAmbientCapture(enabled: Boolean) {
        coreRuntime?.setAmbientCapture(enabled)
    }

    /** Read the ambient-capture flag. */
    fun getAmbientCapture(): Boolean = coreRuntime?.getAmbientCapture() ?: false

    /**
     * List sessions stored on this device.
     *
     * Returns an empty list if the SDK isn't initialized or storage is
     * unavailable. Cloud-only sessions are not returned.
     *
     * @param range Optional time-bounded filter. `null` returns all stored
     *   sessions in reverse-chronological order.
     */
    fun listLocalSessions(range: ai.synheart.core.models.SessionRange? = null): List<SessionRecord> {
        val cr = coreRuntime ?: return emptyList()
        val json = cr.listSessions() ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            val records = mutableListOf<SessionRecord>()
            for (i in 0 until arr.length()) {
                records.add(SessionRecord.fromJson(arr.getJSONObject(i)))
            }
            records
        } catch (_: Exception) { emptyList() }
    }

    /** Get a session summary (decrypted) for the given session. */
    fun getSessionSummary(sessionId: String): org.json.JSONObject? {
        val cr = coreRuntime ?: return null
        val json = cr.getSessionSummary(sessionId) ?: return null
        return try { org.json.JSONObject(json) } catch (_: Exception) { null }
    }

    // ------------------------------------------------------------------ //
    // Research studies                                                    //
    // ------------------------------------------------------------------ //

    /**
     * Enrol the device in a research study by redeeming an access + study code.
     * Enrolment rides the device's signed cloud credential — no tokens are
     * handled by the caller. Returns the service response (enrolment on success,
     * or an `error` key), or null when the runtime is unavailable.
     */
    fun enrolResearchStudy(accessCode: String, studyCode: String): org.json.JSONObject? {
        val cr = coreRuntime ?: return null
        val json = cr.enrolResearchStudy(accessCode, studyCode) ?: return null
        return try { org.json.JSONObject(json) } catch (_: Exception) { null }
    }

    /** Preview an access + study code pair without redeeming the code. */
    fun validateResearchStudyCodes(accessCode: String, studyCode: String): org.json.JSONObject? {
        val cr = coreRuntime ?: return null
        val json = cr.validateResearchStudyCodes(accessCode, studyCode) ?: return null
        return try { org.json.JSONObject(json) } catch (_: Exception) { null }
    }

    /**
     * Withdraw from the device's active research study for this app. No codes —
     * the participant + app come from the device's signed credential. Idempotent.
     */
    fun withdrawResearchStudy(): org.json.JSONObject? {
        val cr = coreRuntime ?: return null
        val json = cr.withdrawResearchStudy() ?: return null
        return try { org.json.JSONObject(json) } catch (_: Exception) { null }
    }

    /**
     * Request erasure of the data the participant contributed to their study for
     * this app — the deletion the consent copy promises alongside withdrawal. No
     * identifiers are passed; the participant + app come from the device's signed
     * credential. When [dryRun] is true the response is an inventory preview and
     * nothing is deleted; a real request is accepted asynchronously and carries a
     * `request_id`. Idempotent. Returns null when the runtime is unavailable.
     */
    fun requestStudyDataDeletion(dryRun: Boolean = false): org.json.JSONObject? {
        val cr = coreRuntime ?: return null
        val json = cr.requestStudyDataDeletion(dryRun) ?: return null
        return try { org.json.JSONObject(json) } catch (_: Exception) { null }
    }

    /** Get decrypted HSI window artifacts for a session. */
    fun getHSIWindows(sessionId: String, range: ai.synheart.core.models.WindowRange? = null): List<org.json.JSONObject> {
        val cr = coreRuntime ?: return emptyList()
        val json = cr.getHsiWindows(
            sessionId,
            startMs = range?.startMs ?: 0,
            endMs = range?.endMs ?: 0,
            limit = range?.limit ?: 0
        ) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (_: Exception) { emptyList() }
    }

    /** Get storage usage statistics. */
    fun getStorageUsage(): ai.synheart.core.models.StorageUsage {
        val cr = coreRuntime ?: return ai.synheart.core.models.StorageUsage(0, emptyMap())
        val json = cr.getStorageUsage() ?: return ai.synheart.core.models.StorageUsage(0, emptyMap())
        return try {
            val obj = org.json.JSONObject(json)
            val totalBytes = obj.optLong("total_bytes", 0)
            val bySession = mutableMapOf<String, Long>()
            obj.optJSONObject("by_session_bytes")?.let { bs ->
                bs.keys().forEach { key -> bySession[key] = bs.optLong(key, 0) }
            }
            ai.synheart.core.models.StorageUsage(totalBytes, bySession)
        } catch (_: Exception) { ai.synheart.core.models.StorageUsage(0, emptyMap()) }
    }

    /** Set retention policy. Deletes sessions older than the given number of days. */
    fun setRetentionDays(days: Int?) {
        if (days == null) return
        coreRuntime?.setRetentionDays(days)
    }

    /** Delete a session and all its artifacts locally. */
    fun deleteLocalSession(sessionId: String) {
        coreRuntime?.deleteSession(sessionId)
    }

    /** Wipe all local data. */
    suspend fun wipeLocalData() {
        if (isRunning) stopSession()
        coreRuntime?.wipeLocalData()
        currentSessionHandle = null
        SynheartLogger.log("[Synheart] Local data wiped via CoreRuntimeBridge")
    }

    /** Request account deletion -- wipes local data and requests server-side deletion. */
    suspend fun requestAccountDeletion(): ai.synheart.core.models.DeletionRequestResult {
        coreRuntime?.requestAccountDeletion()
        wipeLocalData()
        return ai.synheart.core.models.DeletionRequestResult(
            status = "accepted",
            message = "Account deletion requested via CoreRuntimeBridge. Local data wiped."
        )
    }

    /** Cancel a pending account deletion request. */
    suspend fun cancelAccountDeletion(): ai.synheart.core.models.DeletionRequestResult {
        val ok = coreRuntime?.cancelAccountDeletion() ?: false
        return ai.synheart.core.models.DeletionRequestResult(
            status = if (ok) "cancelled" else "error",
            message = if (ok) "Account deletion cancelled via CoreRuntimeBridge."
                      else "Account deletion cancellation failed."
        )
    }

    /** Log out — revoke consent and clear credentials. */
    suspend fun logout() {
        try { consentModule?.revokeAll() } catch (_: Exception) {}
    }

    // The dedicated `sync` subsystem (push/pull) was removed from the Kotlin
    // SDK to match the shared surface — uploads now go through the cloud
    // module on its own schedule, gated by consent. Use the runtime bridge
    // directly if you need the raw FFI sync hooks (`coreRuntime.syncNow()`).

    /**
     * Returns the session module status, if a session is active.
     */
    fun getSessionStatus(): Map<String, Any>? =
        sessionModule?.getStatus()

    /**
     * Returns raw wear samples from the wear module cache for the given window.
     */
    fun getSessionWearSamples(): List<WearSample> =
        wearModule?.rawSamples(WindowType.WINDOW_1H) ?: emptyList()

    /**
     * Process a raw RAMEN vendor event (from the wear SDK) through the
     * wearable event pipeline: normalize -> store -> SRM push -> runtime.
     *
     * @param provider e.g. "whoop", "garmin", "oura"
     * @param eventType e.g. "sleep.updated", "recovery.updated"
     * @param payload decoded JSON payload from the RAMEN EventEnvelope
     * @param eventId RAMEN event ID (used for dedup)
     * @param seq RAMEN sequence number
     * @return the canonical event if processed, null if skipped
     */
    fun processVendorEvent(
        provider: String,
        eventType: String,
        payload: Map<String, Any?>,
        eventId: String,
        seq: Int
    ): ai.synheart.core.models.CanonicalWearableEvent? {
        return wearModule?.processVendorEvent(provider, eventType, payload, eventId, seq)
    }

    /** Activate a feature. If all four authorities are satisfied, the feature's module starts. */
    fun activate(feature: SynheartFeature) {
        activationManager?.activate(feature)
        reevaluateFeature(feature)
    }

    /** Deactivate a feature. Stops the feature's module if running. */
    fun deactivate(feature: SynheartFeature) {
        activationManager?.deactivate(feature)
        reevaluateFeature(feature)
    }

    /** Check whether a feature is currently activated by the developer. */
    fun isActivated(feature: SynheartFeature): Boolean {
        return activationManager?.isActivated(feature) ?: false
    }

    /** Return the set of all currently activated features. */
    fun activatedFeatures(): Set<SynheartFeature> {
        return activationManager?.activatedFeatures() ?: emptySet()
    }

    /**
     * Initialize Synheart Core SDK
     *
     * This must be called before any other operations.
     *
     * Example:
     * ```kotlin
     * Synheart.initialize(
     *     context = context,
     *     config = SynheartConfig(
     *         appId = "com.example.app",
     *         subjectId = "anon_user_123"
     *     )
     * )
     * ```
     */
    suspend fun initialize(
        context: Context,
        config: SynheartConfig? = null,
        userId: String? = null,
        autoStart: Boolean = false
    ) = lifecycleMutex.withLock {
        if (isConfigured) {
            return@withLock // No-op if already initialized
        }

        if (config != null) {
            config.validate()
        }

        this.context = context.applicationContext
        this.userId = userId ?: config?.subjectId

        try {
            SynheartLogger.log("[Synheart] Initializing...")

            // Route the runtime's own logs wherever the host asked, before any
            // native work. Opt-in and easy to miss: with no filter the runtime
            // logs nowhere, so the lines that explain a stalled integration do
            // not exist and the silence reads as "nothing happened".
            (config ?: SynheartConfig()).runtimeLogEnvFilter
                ?.takeIf { it.isNotBlank() }
                ?.let { filter ->
                    val rc = runCatching { initRuntimeLogging(filter) }.getOrDefault(-1)
                    SynheartLogger.log("[Synheart] runtime logging filter='$filter' rc=$rc")
                }

            // 1. Initialize capability module with token validation
            SynheartLogger.log("[Synheart] Initializing capability module...")
            capabilityModule = CapabilityModule()
            val resolvedConfig = config ?: SynheartConfig()
            if (resolvedConfig.deviceAuthConfig != null) {
                // Registration and the verified consent token belong to the
                // runtime and wait for cloudUpload consent. Defaults are the
                // provisional SDK-side gates until then.
                SynheartLogger.log("[Synheart] Device auth configured; it activates when cloudUpload consent is granted.")
                capabilityModule!!.loadDefaults()
            } else if (resolvedConfig.capabilityToken != null && resolvedConfig.capabilitySecret != null) {
                capabilityModule!!.loadFromToken(resolvedConfig.capabilityToken, resolvedConfig.capabilitySecret)
            } else if (resolvedConfig.allowUnsignedCapabilities) {
                SynheartLogger.log("[Synheart] WARNING: Running with unsigned default capabilities. Do not use in production.")
                capabilityModule!!.loadDefaults()
            } else {
                throw IllegalStateException(
                    "Capability token and secret are required. Provide deviceAuthConfig, " +
                        "capabilityToken + capabilitySecret, or set allowUnsignedCapabilities=true for debug/testing.",
                )
            }

            // 2. Initialize consent module
            SynheartLogger.log("[Synheart] Initializing consent module...")
            consentModule = ConsentModule(context = this.context!!)
            // Device-signing for outbound requests is owned by the cloud /
            // upload path (DeviceAuthProvider) directly against
            // SynheartAuth.shared — the consent module no longer carries
            // a per-request signer hook, matching the shared surface.

            // 3. Register modules
            moduleManager.registerModule(capabilityModule!!)
            moduleManager.registerModule(consentModule!!)

            // 4. Initialize data collection modules
            SynheartLogger.log("[Synheart] Initializing data modules...")
            // Attach a REAL biosignal source when the host declared wearConfig.
            //
            // Until now nothing in this SDK registered one, so the wear module's
            // only source was the synthetic generator — and with that correctly
            // disabled it had no source at all, leaving biosignals reachable
            // only through the host's own pushWearHr / pushRr calls.
            // `synheart-wear` is already a dependency and ships the Health
            // Connect and BLE adapters, so the bridge is all that was missing.
            //
            // Built only when wearConfig is declared: constructing SynheartWear
            // touches Health Connect, which a host that never asked for
            // biosignals should not pay for.
            val wearSources = if (resolvedConfig.wearConfig != null) {
                runCatching { listOf(SynheartWearSourceHandler(this.context!!)) }
                    .onFailure {
                        SynheartLogger.log(
                            "[Synheart] could not attach the wear source: ${it.message}",
                        )
                    }
                    .getOrNull()
            } else {
                null
            }
            wearModule = WearModule(
                capabilities = capabilityModule!!,
                consent = consentModule!!,
                sources = wearSources,
                allowSynthetic = resolvedConfig.allowSyntheticBiosignals,
                autoStartOnConsent = resolvedConfig.wearConfig?.autoStartPlatformHealth ?: true,
            )
            phoneModule = PhoneModule(
                capabilities = capabilityModule!!,
                consent = consentModule!!
            )
            behaviorModule = BehaviorModule(
                capabilities = capabilityModule!!,
                consent = consentModule!!
            )

            // The watch relay needs no consent gate of its own: the watch runs
            // its own session and applies its own, and nothing is collected on
            // this device. Registered outside moduleManager for the same reason
            // — it has no start/stop tied to a phone session.
            // Watch heart rate goes straight into the runtime, which is what
            // gives HSI its physiology: the phone has no PPG, so without this
            // every canonical axis stays at zero confidence however long the
            // watch measures.
            watchSessionModule = WatchSessionModule(
                context = this.context!!,
                scope = scope,
                onHrSample = { tsMs, bpm -> pushWearHr(tsMs, bpm) },
            ).apply { initialize() }

            moduleManager.registerModule(wearModule!!, dependsOn = listOf("capabilities", "consent"))
            moduleManager.registerModule(phoneModule!!, dependsOn = listOf("capabilities", "consent"))
            moduleManager.registerModule(behaviorModule!!, dependsOn = listOf("capabilities", "consent"))

            // 5. Initialize all modules
            SynheartLogger.log("[Synheart] Initializing all modules...")
            moduleManager.initializeAll()

            // 6. Register consent change listener
            previousConsent = consentModule!!.current()
            consentModule!!.addListener { newConsent ->
                handleConsentChange(newConsent)
            }

            // 7. Create SessionModule with adapted providers
            SynheartLogger.log("[Synheart] Initializing SessionModule...")
            val biosignalAdapter = WearModuleBiosignalAdapter(wearModule!!)
            val behaviorAdapter = BehaviorModuleAdapter(behaviorModule!!)
            sessionModule = SessionModule(
                biosignalProvider = biosignalAdapter,
                behaviorProvider = behaviorAdapter
            )
            SynheartLogger.log("[Synheart] SessionModule initialized")

            // 8. Create activation manager and auto-activate from config
            activationManager = ActivationManager()
            activationManager!!.activateFromConfig(resolvedConfig)

            synheartConfig = resolvedConfig

            // Config supplies the default; setBatchIngestOnStop still overrides
            // it at runtime.
            if (batchIngestOnStop == null) {
                batchIngestOnStop = resolvedConfig.batchIngestOnStop
            }

            // 9. Attach WearableEventProcessor (bridge wired after coreRuntime init)
            if (wearModule != null) {
                val processor = ai.synheart.core.modules.wear.WearableEventProcessor(
                    bridge = null, // will be updated after coreRuntime init
                    subjectId = resolvedConfig.subjectId,
                    deviceInstallId = resolvedConfig.deviceId
                )
                wearModule!!.setEventProcessor(processor)
            }

            // Configure synheart-auth for device attestation + signing
            // Device attestation + signing. The origin comes from the host's
            // DeviceAuthConfig, falling back to the resolved auth base URL —
            // the SDK ships no built-in host (see ApiEndpoints).
            val authBaseUrl = resolvedConfig.deviceAuthConfig?.authBaseUrl
                ?.takeIf { it.isNotEmpty() }
                ?: ai.synheart.core.config.ApiEndpoints.resolvedAuthBaseUrl
            if (resolvedConfig.appId.isNotEmpty() && this.context != null &&
                authBaseUrl.isNotEmpty()
            ) {
                // Keystore keys and on-disk registration state first: without
                // it the shared instance falls back to in-memory defaults and a
                // host signing through it loses its identity on every restart.
                // The runtime's own device key is separate (DeviceAuthCrypto).
                ai.synheart.auth.SynheartAuth.initialize(this.context!!)
                ai.synheart.auth.SynheartAuth.shared.configure(authBaseUrl)
            }

            try {
                // Single-sourced with the secondary-instance path so the two
                // cannot drift; see `buildRuntimeConfigMap` for why the
                // `ingest` / `device_auth` gates matter.
                //
                // The native create (store open and migrations, cloud
                // connector, identity restore) blocks for 0.5-1.5 s on a
                // mid-range phone. Hosts call `initialize` from the main
                // thread (`viewModelScope.launch`), so run it on IO.
                val runtimeConfig = ai.synheart.core.config.buildRuntimeConfigMap(
                    resolvedConfig,
                    dataDir = this.context?.filesDir?.absolutePath,
                ).toString()
                runtimeError = null
                // Version gate, run on the handle-free build info BEFORE
                // synheart_core_new, so an incompatible runtime never gets a
                // handle (or runs its init) at all. The C ABI is additive, so an
                // old vendored library links fine and diverges silently; this
                // is where it becomes visible.
                if (CoreRuntimeNative.INSTANCE != null) {
                    val info = try {
                        CoreRuntimeBridge.buildInfoOrThrow()
                    } catch (e: UnsatisfiedLinkError) {
                        // The library loaded but lacks synheart_core_build_info,
                        // so nothing else it exports can be trusted either.
                        throw SynheartRuntimeException.unidentified(cause = e.toString())
                    }
                    val compat = RuntimeCompat.check(info)
                    runtimeCompatibility = compat
                    SynheartLogger.log(compat.message)
                    if (!compat.isAcceptable) {
                        throw SynheartRuntimeException.incompatible(compat)
                    }
                }
                coreRuntime = withContext(Dispatchers.IO) {
                    ai.synheart.core.bridge.CoreRuntimeBridge.create(runtimeConfig)
                }
                if (coreRuntime == null) {
                    // Degraded init is intentional (apps and tests run without a
                    // native library), but the developer needs the reason, not a
                    // generic warning.
                    runtimeError = CoreRuntimeNative.loadFailure?.let {
                        SynheartRuntimeException.loadFailure(
                            SynheartRuntimeException.classifyLoadFailure(it),
                            cause = it,
                        )
                    }
                    runtimeError?.let { SynheartLogger.log("[Synheart] ${it.message}") }
                    CoreRuntimeBridge.lastCreateError?.let {
                        SynheartLogger.log("[Synheart] runtime create failed: $it")
                    }
                }
                if (coreRuntime != null) {
                    SynheartLogger.log("[Synheart] Native CoreRuntimeBridge initialized")

                    // Capture the canonical subject the runtime resolved (a
                    // device-auth derive may have changed it) so SDK subject
                    // checks match the native source of truth.
                    syncSubjectFromNative()

                    // Device auth: hand the runtime its Keystore crypto + secure
                    // storage callbacks before any registration so consent tokens
                    // persist and can be minted. Best-effort.
                    try {
                        this.context?.let { DeviceAuthCallbacks.attachContext(it) }
                        val storageRc = coreRuntime!!.setStorageCallbacks()
                        if (storageRc != 0) {
                            SynheartLogger.log("[Synheart] set_storage_callbacks rc=$storageRc; state will not persist")
                        }
                        val cryptoRc = coreRuntime!!.setSdkCryptoCallbacks()
                        if (cryptoRc != 0) {
                            SynheartLogger.log("[Synheart] set_crypto_callbacks rc=$cryptoRc; device auth unavailable")
                        }
                    } catch (e: Exception) {
                        SynheartLogger.log("[Synheart] device-auth callback wiring failed: ${e.message}")
                    }

                    // Configure the runtime's cloud consent client (base URL + app
                    // id) so it can mint/refresh consent tokens. Best-effort.
                    try {
                        // Empty means the host named no environment; the
                        // runtime keeps whatever origin its own config resolved.
                        val cloudBaseUrl = resolvedConfig.cloudConfig?.baseUrl
                            ?.takeIf { it.isNotEmpty() }
                            ?: ai.synheart.core.config.ApiEndpoints.resolvedConsentBaseUrl
                        if (cloudBaseUrl.isNotEmpty()) {
                            coreRuntime!!.consentConfigureCloud(cloudBaseUrl, resolvedConfig.appId)
                        }
                    } catch (e: Exception) {
                        SynheartLogger.log("[Synheart] consentConfigureCloud failed: ${e.message}")
                    }

                    // Adopt the runtime's persisted consent into the SDK's own
                    // mirror. This has to happen on EVERY launch, not just after
                    // a submit.
                    //
                    // The runtime stores consent offline-first and restores it at
                    // startup; the SDK mirror starts empty. Only
                    // consentSubmitForm synced the two, so on the second launch
                    // the runtime reported every channel granted while
                    // `consentModule.current()` said none was. Everything that
                    // gates on the mirror then failed closed:
                    // `reevaluateAllFeatures` started each module from
                    // `startAll()` and stopped it again a millisecond later, so a
                    // session collected NOTHING after a restart while the consent
                    // screen showed all-granted. The self-heal below was dead for
                    // the same reason — `cloudUpload` was never seen as true.
                    try {
                        syncConsentModuleFromRuntime()
                    } catch (e: Exception) {
                        SynheartLogger.log(
                            "[Synheart] consent mirror sync failed: ${e.message}; " +
                                "modules will not start until consent is re-submitted",
                        )
                    }

                    // Self-heal: if cloud upload was granted in a prior session,
                    // ensure a consent token exists for the CURRENT subject so
                    // uploads resume immediately (reissues a token left by a
                    // different subject). Best-effort — never blocks init.
                    try {
                        if (consentModule?.current()?.cloudUpload == true) {
                            ensureCloudConsentReady()
                        }
                    } catch (e: Exception) {
                        SynheartLogger.log("[Synheart] init consent self-heal failed: ${e.message}")
                    }

                    // Wire HSI callback (consent-gated) + bridge to session engine.
                    // The body lives in [deliverHsiWindow] so the host-driven
                    // tick family reaches the same streams by the same rules.
                    coreRuntime!!.setHsiCallback { hsiJson -> deliverHsiWindow(hsiJson) }
                    SynheartLogger.log(
                        if (coreRuntime!!.isHsiBuffered) {
                            "[Synheart] HSI delivery: buffered (ring " +
                                "${CoreRuntimeBridge.hsiBufferCapacity}, drain " +
                                "${CoreRuntimeBridge.hsiDrainIntervalMs} ms)"
                        } else {
                            "[Synheart] HSI delivery: push callback — runtime predates " +
                                "0.31.1 buffered delivery; the callback-lifetime exposure " +
                                "remains until the vendored runtime is updated."
                        },
                    )

                    // Update WearableEventProcessor with the live bridge
                    wearModule?.eventProcessor?.updateBridge(coreRuntime)

                    // Feed the engine.
                    //
                    // Without these the modules collect into their own caches
                    // and the runtime receives nothing, so a correctly
                    // configured session produces no HSI at all — and an idle
                    // engine looks exactly like a starved one from outside.
                    // Behavior is the one source needing no sensor and no
                    // wearable, so on a bare phone it is the whole input.
                    behaviorModule?.pushBehaviorToRuntime = { tsMs, eventType, value ->
                        coreRuntime?.pushBehavior(tsMs, eventType, value)
                    }
                    // The rich path, tried first by the module. Returns null when
                    // the vendored runtime predates
                    // `synheart_core_push_behavior_event`, which is the module's
                    // signal to fall back to the int-coded call above. Passing
                    // the null through unchanged is load-bearing — swallowing it
                    // would drop every event on an older runtime instead of
                    // degrading to the legacy path.
                    behaviorModule?.pushBehaviorEventToRuntime = { event ->
                        coreRuntime?.pushBehaviorEvent(event.toJson().toString())
                    }
                    // Republish every rich event the personal runtime receives,
                    // so a host feeding a second [SynheartInstance] — which has
                    // no collectors of its own — can forward what it needs.
                    behaviorModule?.onRuntimeBehaviorEvent = { event ->
                        runtimeBehaviorEventsFlow.tryEmit(event)
                    }
                    // The context-evidence channel, additional to the behaviour
                    // channel above rather than an alternative to it. Different
                    // runtime buffer, different consumer: it feeds the
                    // person-relative context window, the only source of
                    // `context.deviation.*` and so of Cognitive Load's friction
                    // index. Unwired, pause / error / scroll deviation are
                    // structurally zero on every window.
                    behaviorModule?.pushContextEventToRuntime = { event ->
                        coreRuntime?.pushContextEvent(event.toJson().toString())
                    }
                    behaviorModule?.pushAccelToRuntime = { tsMs, ax, ay, az ->
                        coreRuntime?.pushAccel(tsMs, ax, ay, az)
                    }
                    // Input capture (runtime 0.42+): on a phone a quiet window
                    // counts as input-free — and so can be rest that teaches the
                    // resting heart rate and HRV — only while capture is
                    // reported running. See [attachInputCaptureReporter].
                    if (resolvedConfig.behaviorConfig?.reportInputCapture != false) {
                        attachInputCaptureReporter()
                    }
                    // The sensor behind that callback. Nothing fed it before:
                    // this module is driven by the host's touch dispatch, not by
                    // the synheart-behavior collectors, so `emitRawMotionSamples`
                    // turned on a forwarder with no accelerometer behind it and
                    // the kinematic modality could not reach the runtime on
                    // Android at all.
                    this.context?.let { ctx ->
                        behaviorModule?.attachAccelerometer(
                            ctx,
                            enabled = resolvedConfig.resolvedEmitRawMotionSamples,
                        )
                    }

                    // Breathing compliance rides the same RR stream the fusion
                    // pipeline already receives, so it only needs the bridge.
                    breathingModule =
                        ai.synheart.core.modules.breathing.BreathingModule(coreRuntime!!)

                    // Hydrate typed baseline snapshots from local storage so the
                    // per-kind getters return real data immediately after a cold
                    // start, without waiting for a producer to run.
                    baselineSnapshots.wireLocalHydrator { coreRuntime?.baselineHydrateLocal() }
                    try {
                        baselineSnapshots.hydrateFromLocal()
                    } catch (e: Exception) {
                        SynheartLogger.log("[Synheart] baseline hydrate failed: ${e.message}")
                    }
                } else {
                    SynheartLogger.log("[Synheart] Native CoreRuntimeBridge not available — using Kotlin fallback")
                }
            } catch (e: SynheartRuntimeException) {
                // An incompatible runtime is a build-setup error the app must
                // see, not a degraded mode to continue in.
                coreRuntime?.close()
                coreRuntime = null
                throw e
            } catch (e: Exception) {
                SynheartLogger.log("[Synheart] Native CoreRuntimeBridge init failed (non-fatal): $e")
                coreRuntime = null
            }

            isConfigured = true
            SynheartLogger.log("[Synheart] Initialization complete")

            // Auto-start session if requested
            if (autoStart) {
                startSession()
            }
        } catch (e: Exception) {
            SynheartLogger.log("[Synheart] Initialization failed: $e")
            e.printStackTrace()
            throw e
        }
    }

    /**
     * Start a session -- activates permitted modules and begins signal collection.
     *
     * Must be called after [initialize]. No data collection occurs until
     * this method is called.
     */
    suspend fun startSession() {
        if (!isConfigured) {
            throw IllegalStateException("Synheart must be initialized before starting session")
        }
        if (isRunning) {
            return // Already running
        }

        // Start clean: a window id left over from the previous session would
        // otherwise suppress this session's first window, and its buffered
        // windows would show up in `getSessionHsiWindows`.
        resetSessionBuffers()

        // Delegate to native core runtime if available
        coreRuntime?.let { cr ->
            val resultJson = cr.startSession()
            if (resultJson != null) {
                try {
                    val obj = org.json.JSONObject(resultJson)
                    val sessionId = obj.optString("session_id", "")
                    val startedAtMs = obj.optLong("started_at_ms", System.currentTimeMillis())
                    val mode = synheartConfig?.mode ?: SynheartMode.PERSONAL
                    currentSessionHandle = SessionHandle(sessionId = sessionId, startedAtMs = startedAtMs, mode = mode)
                    isRunning = true
                    SynheartLogger.log("[Synheart] Session started via CoreRuntimeBridge")
                    // Still start Kotlin-side modules for data collection pipeline
                    moduleManager.startAll()
                    reevaluateAllFeatures()
                    startForegroundAppReporter()
                    return
                } catch (e: Exception) {
                    SynheartLogger.log("[Synheart] CoreRuntimeBridge startSession parse failed, falling back: $e")
                }
            }
        }

        SynheartLogger.log("[Synheart] Starting session...")
        moduleManager.startAll()

        // Open main collection session via Session SDK
        val nowMs = System.currentTimeMillis()
        val sessionId = "core_$nowMs"
        val sessionConfig = SessionConfig(
            sessionId = sessionId,
            mode = SessionMode.FOCUS,
            durationSec = 86400 // default 24h — long-lived; stop explicitly
        )
        activeMainSessionId = sessionId
        mainSessionJob = scope.launch {
            try {
                sessionModule?.startSession(sessionConfig)?.collect { event ->
                    val eventType = event["type"] as? String
                    if (eventType == "session_summary" || eventType == "session_error") {
                        activeMainSessionId = null
                        if (isRunning) {
                            isRunning = false
                            reevaluateAllFeatures()
                            moduleManager.stopAll()
                            SynheartLogger.log(
                                "[Synheart] Main session ended (duration or stream closed)"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                SynheartLogger.log("[Synheart] Main session stream error: $e")
                activeMainSessionId = null
            }
        }

        val mode = synheartConfig?.mode ?: SynheartMode.PERSONAL
        currentSessionHandle = SessionHandle(sessionId = sessionId, startedAtMs = nowMs, mode = mode)

        isRunning = true
        reevaluateAllFeatures()
        startForegroundAppReporter()
        SynheartLogger.log("[Synheart] Session started")
    }

    /**
     * Stop the current session -- halts module streaming and clears ephemeral buffers.
     */
    suspend fun stopSession() {
        if (!isRunning) {
            return
        }

        // Delegate to native core runtime if available
        coreRuntime?.let { cr ->
            if (cr.stopSession()) {
                SynheartLogger.log("[Synheart] Session stopped via CoreRuntimeBridge")
                maybeFlushOnStop()
                stopForegroundAppReporter()
                currentSessionHandle = null
                isRunning = false
                reevaluateAllFeatures()
                moduleManager.stopAll()
                resetSessionBuffers()
                return
            }
        }

        SynheartLogger.log("[Synheart] Stopping session...")

        // Close main collection session via Session SDK
        if (activeMainSessionId != null) {
            sessionModule?.stopSession(activeMainSessionId!!)
            mainSessionJob?.cancel()
            mainSessionJob = null
            activeMainSessionId = null
        }

        // Auto-ingest session to platform (opt-in)
        val handle = currentSessionHandle
        val piConfig = synheartConfig?.labIngestConfig
        if (piConfig?.autoIngest == true && handle != null) {
            try {
                autoIngestSession(handle)
                SynheartLogger.log("[Synheart] Auto-ingest completed")
            } catch (e: Exception) {
                SynheartLogger.log("[Synheart] Auto-ingest failed: $e")
            }
        }

        stopForegroundAppReporter()
        currentSessionHandle = null
        isRunning = false
        reevaluateAllFeatures()
        moduleManager.stopAll()
        SynheartLogger.log("[Synheart] Session stopped")
    }

    // ── Input capture ────────────────────────────────────────────────────

    private var inputCaptureGate: ai.synheart.core.modules.behavior.InputCaptureGate? = null
    private var inputCaptureLifecycle: android.app.Application.ActivityLifecycleCallbacks? = null

    /**
     * Report input capture running while the behaviour module tracks with
     * consent and an Activity of this app is started. The interaction this SDK
     * sees is the host's own, so outside the app nothing is captured and the
     * runtime must not read the person's quiet windows as input-free.
     */
    private fun attachInputCaptureReporter() {
        val module = behaviorModule ?: return
        if (inputCaptureGate != null) return
        val gate = ai.synheart.core.modules.behavior.InputCaptureGate { running ->
            val accepted = coreRuntime?.setInputCapture(running, System.currentTimeMillis())
            SynheartLogger.log("[Synheart] input capture ${if (running) "running" else "stopped"} (accepted=$accepted)")
        }
        inputCaptureGate = gate
        module.onInputCaptureChanged = { gate.setTracking(it) }

        val app = context?.applicationContext as? android.app.Application ?: return
        var started = 0
        val callbacks = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                if (started++ == 0) gate.setForeground(true)
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) gate.setForeground(false)
            }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) = Unit
            override fun onActivityResumed(a: android.app.Activity) = Unit
            override fun onActivityPaused(a: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) = Unit
            override fun onActivityDestroyed(a: android.app.Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        inputCaptureLifecycle = callbacks
        // Initialized from an already-started Activity, the first
        // onActivityStarted has passed; seed from the process importance.
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        if (info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) {
            started = 1
            gate.setForeground(true)
        }
    }

    private fun detachInputCaptureReporter() {
        inputCaptureLifecycle?.let { cb ->
            (context?.applicationContext as? android.app.Application)?.unregisterActivityLifecycleCallbacks(cb)
        }
        inputCaptureLifecycle = null
        behaviorModule?.onInputCaptureChanged = null
        inputCaptureGate?.reset()
        inputCaptureGate = null
    }

    // ── Foreground-app identity ──────────────────────────────────────────

    /**
     * Resolves the foreground app for the life of the session. See
     * [ai.synheart.core.config.BehaviorConfig.reportForegroundApp] for why an
     * app identity is load-bearing rather than decorative.
     */
    private var activeForegroundAppReporter: ai.synheart.core.modules.behavior.ForegroundAppReporter? = null

    /**
     * Gates the reporter on app lifecycle.
     *
     * The default self source reports *this* app's id, which is the truth while
     * the person is here and a lie the moment they leave — a heartbeat that
     * kept asserting it from the background would attribute another app's
     * window to this one. So it runs only while an Activity is started, and
     * resumes with an immediate resolve so the window the person came back into
     * is typed. Counted, not per-Activity: a transition between two of the
     * host's own Activities goes stop→start with the count never reaching 0.
     */
    private var foregroundGate: android.app.Application.ActivityLifecycleCallbacks? = null
    private var startedActivities = 0

    /** The reporter, for host diagnostics. Null when off or no usable id was found. */
    val foregroundAppReporter: ai.synheart.core.modules.behavior.ForegroundAppReporter?
        get() = activeForegroundAppReporter

    /**
     * Pick a foreground-app identity: explicit config, else the attestation
     * package name, else the application's own package name. `appId` is NOT a
     * fallback — hosts legitimately set it to a Synheart-issued `app_…` id,
     * which would never match the taxonomy.
     */
    private fun resolveForegroundAppId(): String? {
        val behavior = synheartConfig?.behaviorConfig
        behavior?.foregroundAppId?.takeIf { it.isNotEmpty() }?.let { return it }
        synheartConfig?.deviceAuthConfig?.packageName?.takeIf { it.isNotEmpty() }?.let { return it }
        return context?.packageName
    }

    private fun startForegroundAppReporter() {
        // A host that passes no BehaviorConfig still gets the reporter: the
        // field defaults to true, and an absent config is "I did not think about
        // this", not "do not report".
        val behavior = synheartConfig?.behaviorConfig ?: ai.synheart.core.config.BehaviorConfig()
        if (!behavior.reportForegroundApp) return
        if (activeForegroundAppReporter != null) return

        val source = behavior.foregroundAppSource
            ?: resolveForegroundAppId()?.let {
                ai.synheart.core.modules.behavior.SelfForegroundAppSource(it)
            }
        if (source == null) {
            SynheartLogger.log(
                "[Synheart] reportForegroundApp is on but no usable application id was found — " +
                    "set BehaviorConfig.foregroundAppId. Until then every window is typed " +
                    "against the Unknown app category, whose interpretation-mask row is all zeros.",
            )
            return
        }

        val reporter = ai.synheart.core.modules.behavior.ForegroundAppReporter(
            source = source,
            push = { event -> coreRuntime?.pushBehaviorEvent(event.toJson().toString()) },
            scope = scope,
        )
        activeForegroundAppReporter = reporter
        reporter.start()
        attachForegroundGate(reporter)
    }

    private fun attachForegroundGate(reporter: ai.synheart.core.modules.behavior.ForegroundAppReporter) {
        if (foregroundGate != null) return
        val app = context?.applicationContext as? android.app.Application ?: return
        startedActivities = 0
        val gate = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                if (startedActivities++ == 0) reporter.start()
            }
            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) reporter.stop()
            }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) = Unit
            override fun onActivityResumed(a: android.app.Activity) = Unit
            override fun onActivityPaused(a: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) = Unit
            override fun onActivityDestroyed(a: android.app.Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(gate)
        foregroundGate = gate
    }

    private fun stopForegroundAppReporter() {
        foregroundGate?.let { gate ->
            (context?.applicationContext as? android.app.Application)?.unregisterActivityLifecycleCallbacks(gate)
        }
        foregroundGate = null
        activeForegroundAppReporter?.stop()
        activeForegroundAppReporter = null
    }

    /**
     * Auto-ingest a session payload built from SDK internal data.
     */
    private suspend fun autoIngestSession(session: SessionHandle) {
        coreRuntime?.flushUploads()
    }

    /**
     * Check if user has granted a specific consent.
     *
     * @param consentType One of: `"biosignals"`, `"behavior"`,
     *   `"phoneContext"` (alias `"motion"`), `"cloudUpload"`,
     *   `"focusEstimation"`, `"emotionEstimation"`, `"syni"`.
     *   Unknown values return `false`.
     *
     * Example:
     * ```kotlin
     * val hasConsent = Synheart.hasConsent("biosignals")
     * ```
     */
    suspend fun hasConsent(consentType: String): Boolean {
        // The runtime is the authority when it is loaded: it applies the cloud
        // gate on top of the user's choice, which is exactly what a caller
        // gating an upload needs. Both spellings are accepted and translated —
        // passing the caller's through unchanged made neither work, since the
        // runtime does not define `cloudUpload` and the SDK's own switch does
        // not match `cloud_upload`.
        coreRuntime?.let { return it.hasConsent(runtimeConsentKey(consentType)) }

        val consent = consentModule?.current() ?: return false
        return when (sdkConsentKey(consentType)) {
            "biosignals" -> consent.biosignals
            "behavior" -> consent.behavior
            "phoneContext" -> consent.phoneContext
            "cloudUpload" -> consent.cloudUpload
            "focusEstimation" -> consent.focusEstimation
            "emotionEstimation" -> consent.emotionEstimation
            "vendorSync" -> consent.vendorSync
            "research" -> consent.research
            "syni" -> consent.syni
            else -> false
        }
    }

    /**
     * Grant consent for a specific data type.
     *
     * @param consentType One of: `"biosignals"`, `"behavior"`,
     *   `"phoneContext"` (alias `"motion"`), `"cloudUpload"`,
     *   `"focusEstimation"`, `"emotionEstimation"`, `"syni"`.
     *   Unknown values are silently ignored.
     * @throws IllegalStateException if the consent module isn't initialized.
     *
     * Example:
     * ```kotlin
     * Synheart.grantConsent("biosignals")
     * ```
     */
    suspend fun grantConsent(consentType: String) {
        // The runtime keys consent on snake_case; a camelCase key reaches it
        // unrecognized and is silently ignored, leaving the SDK's mirror and
        // the runtime's gate disagreeing.
        val runtimeKey = runtimeConsentKey(consentType)
        val sdkKey = sdkConsentKey(consentType)

        // Delegate to native core runtime if available
        coreRuntime?.let { cr ->
            if (cr.grantConsent(runtimeKey)) {
                SynheartLogger.log("[Synheart] Consent '$runtimeKey' granted via CoreRuntimeBridge")
            }
            // Fall through to also update Kotlin-side consent module for module gating
        }

        if (consentModule == null) {
            throw IllegalStateException("Consent module not initialized")
        }

        val current = consentModule?.current() ?: ConsentSnapshot.none()
        val updated = when (sdkKey) {
            "biosignals" -> current.copy(biosignals = true)
            "behavior" -> current.copy(behavior = true)
            "phoneContext" -> current.copy(phoneContext = true)
            "cloudUpload" -> current.copy(cloudUpload = true)
            "focusEstimation" -> current.copy(focusEstimation = true)
            "emotionEstimation" -> current.copy(emotionEstimation = true)
            "vendorSync" -> current.copy(vendorSync = true)
            "research" -> current.copy(research = true)
            "syni" -> current.copy(syni = true)
            else -> current
        }

        consentModule?.updateConsent(updated)

        // Granting cloud upload should immediately mint a consent token for the
        // current subject so pending data can flush. Best-effort.
        if (sdkKey == "cloudUpload") {
            try {
                ensureCloudConsentReady()
            } catch (e: Exception) {
                SynheartLogger.log("[Synheart] ensureCloudConsentReady after grant failed: ${e.message}")
            }
        }
    }

    /**
     * Ensure a cloud consent token exists for the current subject so pending data
     * can upload. Short-circuits when a valid, subject-matched token is already
     * granted; otherwise reissues it by submitting the current consent form.
     * Returns true when a usable token is in place. Safe to call repeatedly; never
     * throws fatally.
     */
    suspend fun ensureCloudConsentReady(): Boolean {
        val cr = coreRuntime ?: return false

        // Cloud upload must be granted (effective state is token-authoritative).
        val effective = cr.consentEffectiveState()?.let { runCatching { JSONObject(it) }.getOrNull() }
        val cloudGranted =
            effective?.optBoolean("cloud_upload", effective.optBoolean("cloudUpload", false)) == true
        if (!cloudGranted) return false

        val status = cr.consentStatus()?.let { runCatching { JSONObject(it).optString("status") }.getOrNull() }
        val needsRefresh = runCatching { cr.consentNeedsTokenRefresh() }.getOrDefault(false)
        if (CloudConsentLogic.isReadyWithoutReissue(status, needsRefresh, consentTokenSubjectStale())) {
            return true
        }

        // The runtime can only mint once the device is registered (device-signed).
        // Register on first use; idempotent — skip when already registered.
        val clientId = subjectId
        val authStatus = cr.deviceAuthStatus()?.let {
            runCatching { JSONObject(it).optString("status") }.getOrNull()
        }
        if (authStatus != "registered" && !clientId.isNullOrEmpty()) {
            val outcome = registerDevice(cr, clientId)
            if (!outcome.ok) {
                SynheartLogger.log("[Synheart] device registration failed: ${outcome.error ?: "no device_id"}")
                return false
            }
        }

        // Reissue: take the editable form, force allow_cloud, submit to mint.
        val formJson = cr.consentGetEditableForm() ?: return false
        val form = runCatching { JSONObject(formJson) }.getOrNull() ?: return false
        form.put("allow_cloud", true)

        val resultJson = cr.consentSubmitForm(
            synheartConfig?.deviceId,
            "android",
            subjectId,
            form.toString(),
        ) ?: return false
        val result = runCatching { JSONObject(resultJson) }.getOrNull() ?: return false
        if (result.has("error")) {
            SynheartLogger.log("[Synheart] consent submit error: ${result.optString("error")}")
            return false
        }
        val tokenObj = result.optJSONObject("token")
        if (!CloudConsentLogic.submitIssuedToken(result.optBoolean("synced", false), tokenObj != null)) {
            SynheartLogger.log("[Synheart] consent submit accepted but no token issued (cloud unavailable / device not registered?)")
            return false
        }
        // Record the subject the token was minted under (the runtime mints under
        // the configured subject_id) for the subject-stale check.
        currentTokenSubject =
            tokenObj?.optString("user_id")?.takeIf { it.isNotEmpty() }
                ?: tokenObj?.optJSONObject("claims")?.optString("user_id")?.takeIf { it.isNotEmpty() }
                ?: subjectId

        val refreshed = cr.consentStatus()?.let { runCatching { JSONObject(it).optString("status") }.getOrNull() }
        return refreshed?.lowercase() == "granted" &&
            !runCatching { cr.consentNeedsTokenRefresh() }.getOrDefault(true)
    }

    /**
     * True when the issued cloud consent token was minted for a DIFFERENT subject
     * than the current one (e.g. after an account re-key). Conservative: false
     * when there's no token or the subject is unknown.
     */
    fun consentTokenSubjectStale(): Boolean =
        CloudConsentLogic.isTokenSubjectStale(currentTokenSubject, subjectId)

    /**
     * Rebind the runtime subject id when the signed-in identity changes, then
     * re-mint cloud consent for the new subject if needed — without a full
     * dispose/reinit. Prefer this over re-initializing the SDK on sign-in.
     *
     * The native runtime atomically re-points consent (`cached_subject_id` +
     * token slot) and the cloud connector; this syncs the SDK subject and runs
     * the self-heal so a stale token is reissued before the next upload. Returns
     * true when applied (false on a runtime that lacks the symbol).
     */
    suspend fun rebindSubjectId(subjectId: String): Boolean {
        val cr = coreRuntime ?: return false
        val trimmed = subjectId.trim()
        if (trimmed.isEmpty()) return false
        val rc = cr.rebindSubjectId(trimmed)
        if (rc < 0) {
            SynheartLogger.log("[Synheart] rebindSubjectId failed (rc=$rc)")
            return false
        }
        // Keep the SDK subject in lockstep with the native runtime.
        syncSubjectFromNative()
        // rc == 1 => re-mint required; rc == 0 => valid token already loaded.
        // Self-heal regardless: cheap no-op when ready, reissues otherwise.
        runCatching { ensureCloudConsentReady() }
        return true
    }

    /**
     * Revoke consent for a specific data type. Any modules gated on this
     * consent are stopped and queued data discarded per retention policy.
     *
     * @param consentType One of: `"biosignals"`, `"behavior"`,
     *   `"phoneContext"` (alias `"motion"`), `"cloudUpload"`,
     *   `"focusEstimation"`, `"emotionEstimation"`, `"syni"`.
     *   Unknown values are silently ignored.
     * @throws IllegalStateException if the consent module isn't initialized.
     *
     * Example:
     * ```kotlin
     * Synheart.revokeConsent("biosignals")
     * ```
     */
    suspend fun revokeConsent(consentType: String) {
        val runtimeKey = runtimeConsentKey(consentType)
        val sdkKey = sdkConsentKey(consentType)

        // Delegate to native core runtime if available
        coreRuntime?.let { cr ->
            if (cr.revokeConsent(runtimeKey)) {
                SynheartLogger.log("[Synheart] Consent '$runtimeKey' revoked via CoreRuntimeBridge")
            }
            // Fall through to also update Kotlin-side consent module for module gating
        }

        if (consentModule == null) {
            throw IllegalStateException("Consent module not initialized")
        }

        val current = consentModule?.current() ?: ConsentSnapshot.none()
        val updated = when (sdkKey) {
            "biosignals" -> current.copy(biosignals = false)
            "behavior" -> current.copy(behavior = false)
            "phoneContext" -> current.copy(phoneContext = false)
            "cloudUpload" -> current.copy(cloudUpload = false)
            "focusEstimation" -> current.copy(focusEstimation = false)
            "emotionEstimation" -> current.copy(emotionEstimation = false)
            "vendorSync" -> current.copy(vendorSync = false)
            "research" -> current.copy(research = false)
            "syni" -> current.copy(syni = false)
            else -> current
        }

        consentModule?.updateConsent(updated)
    }

    /**
     * Consent keys the SDK accepts, mapped to the snake_case spelling the
     * runtime defines.
     *
     * The two layers disagree on spelling: hosts and the SDK's own snapshot
     * use camelCase, the runtime's consent gate uses snake_case. Passing a
     * camelCase key across the FFI boundary leaves the runtime unaware of a
     * grant the SDK believes it made.
     */
    private val consentKeyCamelToSnake = mapOf(
        "biosignals" to "biosignals",
        "behavior" to "behavior",
        "phoneContext" to "phone_context",
        "cloudUpload" to "cloud_upload",
        "focusEstimation" to "focus_estimation",
        "emotionEstimation" to "emotion_estimation",
        "vendorSync" to "vendor_sync",
        "research" to "research",
        "syni" to "syni",
    )

    /**
     * Accept either spelling, return the snake_case key the runtime defines.
     * `motion` is a long-standing alias for `phoneContext`. An unrecognized
     * value passes through so a newer consent type still reaches the runtime
     * rather than being silently rewritten.
     */
    internal fun runtimeConsentKey(consentType: String): String {
        if (consentType == "motion") return "phone_context"
        return consentKeyCamelToSnake[consentType] ?: consentType
    }

    /** Accept either spelling, return the camelCase key the SDK switches on. */
    internal fun sdkConsentKey(consentType: String): String {
        if (consentType == "motion") return "phoneContext"
        if (consentKeyCamelToSnake.containsKey(consentType)) return consentType
        return consentKeyCamelToSnake.entries
            .firstOrNull { it.value == consentType }?.key
            ?: consentType
    }

    /**
     * Get current HSI JSON state (latest)
     */
    val currentState: String?
        get() = _hsiJsonFlow.value

    /**
     * Get current consent snapshot
     */
    val currentConsent: ConsentSnapshot?
        get() = consentModule?.current()

    /**
     * Update consent
     */
    suspend fun updateConsent(consent: ConsentSnapshot) {
        if (consentModule == null) {
            throw IllegalStateException("Consent module not initialized")
        }
        consentModule?.updateConsent(consent)
    }

    /**
     * Get baseline summary from the native synheart-engine (if available).
     *
     * Returns a JSON string like `{"total":14,"ready":0,"warming":5,"empty":9}`
     * or `null` if the native runtime is not linked.
     */
    val runtimeBaselineSummary: String?
        get() = coreRuntime?.srmOverallStatus()

    /**
     * Get all native runtime baselines as JSON, or `null`.
     */
    val runtimeBaselinesJson: String?
        get() = coreRuntime?.baselinesJson()

    /**
     * Every personal baseline as one opaque base64 snapshot, for a host that
     * persists outside the runtime's data directory. Store it as private
     * health data; never parse it. The runtime seals the same snapshot to its
     * own directory at session end, after every reference refresh and every
     * 15 minutes while windows close, and restores it at startup, so a host
     * that keeps that directory needs neither this nor [loadBaselineSnapshot].
     */
    fun exportBaselineSnapshot(): String? = coreRuntime?.exportBaselineSnapshot()

    /**
     * Restore a snapshot from [exportBaselineSnapshot]. `false` when the
     * runtime refused it (damaged, from a newer build, or another subject's);
     * the baselines are then left as they were. A snapshot from a runtime
     * before 0.42 is always refused, and the baselines start cold once.
     * `null` when the runtime is unavailable.
     */
    fun loadBaselineSnapshot(snapshotB64: String): Boolean? =
        coreRuntime?.loadBaselineSnapshot(snapshotB64)

    /**
     * The native runtime's semantic version, or null when the shared library
     * is absent.
     *
     * Distinct from [SYNHEART_CORE_VERSION], which is this Kotlin SDK's own
     * version. For the full build metadata use [buildInfo]; for the runtime's
     * live state use [runtimeDiagnostics].
     */
    val runtimeVersion: String?
        get() = CoreRuntimeBridge.runtimeVersion()

    /**
     * Result of the runtime gate run at initialisation: the loaded runtime's
     * ABI against [RuntimeCompat.abiRange], and its version against
     * [RuntimeCompat.MINIMUM] / [RuntimeCompat.WRITTEN_AGAINST]. Null before
     * initialisation. When it is not acceptable, [initialize] throws a
     * [SynheartRuntimeException] (kind `INCOMPATIBLE`) carrying the same
     * message; between minimum and written-against it logs a warning once.
     */
    var runtimeCompatibility: RuntimeCompatResult? = null
        private set

    /**
     * Why the native runtime is unavailable after [initialize], or null when it
     * loaded. Set for a missing, wrong-architecture or unloadable library,
     * which leave initialisation degraded (no HSI) instead of throwing. Its
     * [SynheartRuntimeException.installCommand] is the fix.
     */
    var runtimeError: SynheartRuntimeException? = null
        private set

    /**
     * The structured error from the most recent runtime call that reported an
     * outcome, or null when that call succeeded: `code`, `message`,
     * `retryable`, plus `ownerKind`, `recoveryKind`, `recoveryCall`, `reason`,
     * `argument`, `hint`, `op`, `errorId` and `report`. Read it straight after
     * the failing call. Requires a runtime with ABI 2.0
     * (`synheart_core_last_error_json`); on older runtimes it stays null.
     */
    val lastNativeError: SynheartNativeError?
        get() = coreRuntime?.lastError

    private fun handleConsentChange(newConsent: ConsentSnapshot) {
        previousConsent = newConsent
        reevaluateAllFeatures()
    }

    /**
     * Reevaluate whether a single feature should be operational.
     *
     * isOperational = activated AND hasConsent AND capabilityAllowed AND isRunning
     */
    private fun reevaluateFeature(feature: SynheartFeature) {
        val activated = activationManager?.isActivated(feature) ?: false
        val hasConsent = hasConsentForFeature(feature)
        val capabilityAllowed = isCapabilityAllowed(feature)
        val isOperational = activated && hasConsent && capabilityAllowed && isRunning

        when (feature) {
            SynheartFeature.WEAR -> {
                if (isOperational && wearModule?.status != ai.synheart.core.modules.base.ModuleStatus.RUNNING) {
                    scope.launch { try { wearModule?.start() } catch (e: Exception) { SynheartLogger.log("[Synheart] Failed to start wear module: $e") } }
                } else if (!isOperational && wearModule?.status == ai.synheart.core.modules.base.ModuleStatus.RUNNING) {
                    scope.launch { try { wearModule?.stop() } catch (e: Exception) { SynheartLogger.log("[Synheart] Failed to stop wear module: $e") } }
                }
            }
            SynheartFeature.BEHAVIOR -> {
                if (isOperational && behaviorModule?.status != ai.synheart.core.modules.base.ModuleStatus.RUNNING) {
                    scope.launch { try { behaviorModule?.start() } catch (e: Exception) { SynheartLogger.log("[Synheart] Failed to start behavior module: $e") } }
                } else if (!isOperational && behaviorModule?.status == ai.synheart.core.modules.base.ModuleStatus.RUNNING) {
                    scope.launch { try { behaviorModule?.stop() } catch (e: Exception) { SynheartLogger.log("[Synheart] Failed to stop behavior module: $e") } }
                }
            }
            SynheartFeature.PHONE_CONTEXT -> {
                if (isOperational && phoneModule?.status != ai.synheart.core.modules.base.ModuleStatus.RUNNING) {
                    scope.launch { try { phoneModule?.start() } catch (e: Exception) { SynheartLogger.log("[Synheart] Failed to start phone module: $e") } }
                } else if (!isOperational && phoneModule?.status == ai.synheart.core.modules.base.ModuleStatus.RUNNING) {
                    scope.launch { try { phoneModule?.stop() } catch (e: Exception) { SynheartLogger.log("[Synheart] Failed to stop phone module: $e") } }
                }
            }
            SynheartFeature.CLOUD -> { }
            SynheartFeature.SYNSYNC -> { }
            SynheartFeature.SYNI -> { }
        }
    }

    /** Reevaluate all features (e.g. after consent change or session start/stop). */
    private fun reevaluateAllFeatures() {
        for (feature in SynheartFeature.entries) {
            reevaluateFeature(feature)
        }
    }

    /** Check consent for a feature's required consent type. */
    private fun hasConsentForFeature(feature: SynheartFeature): Boolean {
        val consent = consentModule?.current() ?: return false
        return when (feature.requiredConsent) {
            "biosignals" -> consent.biosignals
            "behavior" -> consent.behavior
            "motion" -> consent.phoneContext
            "cloudUpload" -> consent.cloudUpload
            "syni" -> consent.syni
            else -> false
        }
    }

    /** Check whether the CapabilityModule allows a given feature. */
    private fun isCapabilityAllowed(feature: SynheartFeature): Boolean {
        val cap = capabilityModule ?: return false
        return when (feature) {
            SynheartFeature.WEAR -> cap.capability(Module.WEAR) != CapabilityLevel.NONE
            SynheartFeature.BEHAVIOR -> cap.capability(Module.BEHAVIOR) != CapabilityLevel.NONE
            SynheartFeature.PHONE_CONTEXT -> cap.capability(Module.PHONE) != CapabilityLevel.NONE
            SynheartFeature.CLOUD,
            SynheartFeature.SYNSYNC -> cap.capability(Module.CLOUD) != CapabilityLevel.NONE
            SynheartFeature.SYNI -> true // no capability gate for syni yet
        }
    }

    /**
     * Stop Synheart Core SDK
     */
    suspend fun stop() {
        stopSession()
    }

    /**
     * Dispose all resources
     */
    suspend fun dispose() = lifecycleMutex.withLock {
        try {
            stop()

            // Tell the native runtime to stop firing HSI callbacks BEFORE we
            // null the modules they reference. Without this, an in-flight
            // callback can null-deref sessionModule/consentModule mid-teardown.
            coreRuntime?.clearHsiCallback()
            detachInputCaptureReporter()
            coreRuntime?.close()
            coreRuntime = null
            nativeSubjectIdOverride = null
            currentTokenSubject = null

            moduleManager.disposeAll()

            mainSessionJob?.cancel()
            mainSessionJob = null
            hsiToSessionJob?.cancel()
            hsiToSessionJob = null
            activeMainSessionId = null
            sessionModule = null
            // Releases the relay, which unregisters the Data Layer listener.
            // Left dangling it would hold this Context and keep receiving watch
            // events into a module nothing reads.
            watchSessionModule?.dispose()
            watchSessionModule = null

            currentSessionHandle = null
            synheartConfig = null

            breathingModule = null
            baselineSnapshots.wireLocalHydrator(null)
            baselineSnapshots.reset()
            resetSessionBuffers()
            lastUploadBatchIdValue = null
            lastUploadAtValue = null
            lastUploadErrorValue = null
            lastUploadAttemptAtValue = null
            deviceAuthUsedCoreRuntime = false

            consentModule = null
            capabilityModule = null
            wearModule = null
            phoneModule = null
            behaviorModule = null
            activationManager = null
            previousConsent = null
            isConfigured = false
            isRunning = false

            SynheartLogger.log("[Synheart] Disposed")
        } catch (e: Exception) {
            SynheartLogger.log("[Synheart] Dispose failed: $e")
            e.printStackTrace()
        }
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Runtime bridge, diagnostics and logging                            //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * The live runtime bridge, or null before [initialize] / after [dispose].
     *
     * Internal to the SDK — hosts should use the typed facades above. Exposed
     * so sibling facades (`SynheartIngestion`, backfill sinks) reach one
     * handle rather than opening their own.
     */
    val runtimeBridge: CoreRuntimeBridge? get() = coreRuntime

    /** True once [initialize] has completed successfully. */
    val isInitialized: Boolean get() = isConfigured

    /**
     * Whether the native runtime is loaded and usable.
     *
     * False means the shared library was never bundled — the usual cause is an
     * app that did not point `jniLibs.srcDirs` at the vendored runtime. The SDK
     * does not throw in that state: every FFI call degrades to a null/false
     * result, so nothing fails loudly and no HSI ever arrives. Check this
     * first when state does not show up.
     */
    val isRuntimeAvailable: Boolean
        get() = coreRuntime?.isOpen == true && CoreRuntimeBridge.isAvailable()

    /**
     * True when HSI frames are delivered by polling the runtime's ring buffer
     * (runtime ≥ 0.31.1) rather than through a native callback. In buffered
     * mode no function pointer crosses the FFI boundary, so no callback peer
     * can dangle; see `CoreRuntimeBridge.setHsiCallback`. Tune the ring and
     * cadence through `CoreRuntimeBridge.hsiBufferCapacity` /
     * `CoreRuntimeBridge.hsiDrainIntervalMs` before [initialize].
     */
    val isHsiDeliveryBuffered: Boolean
        get() = coreRuntime?.isHsiBuffered ?: false

    /**
     * Frames evicted from the HSI ring since buffered delivery was initialised.
     * `0` unless the host stopped draining for longer than the ring holds; log
     * it beside your frame count for field visibility.
     */
    val droppedHsiFrames: Long
        get() = coreRuntime?.droppedHsiFrames() ?: 0L

    /** Native runtime build metadata (profile, features, commit), or null. */
    fun buildInfo(): JSONObject? = CoreRuntimeBridge.buildInfo()

    /**
     * Full runtime diagnostics, annotated with `missingSymbols` — the symbols
     * the loaded native library turned out not to export. Check that list
     * before concluding a feature is merely disabled.
     */
    fun runtimeDiagnostics(): JSONObject? = coreRuntime?.diagnosticsMap()

    /**
     * Install the runtime's `tracing` subscriber. Call before [initialize] if
     * you need a custom filter or sink; [initialize] does not install logging
     * on your behalf.
     *
     * @param envFilter `RUST_LOG` syntax; null uses the SDK default.
     * @param onLine invoked on a native thread for each line — post to the
     *   main dispatcher before touching UI state.
     */
    fun initRuntimeLogging(envFilter: String? = null, onLine: ((String) -> Unit)? = null): Int =
        CoreRuntimeBridge.initLogging(envFilter, onLine)

    /**
     * Install logging in buffered mode and drain it yourself with
     * [drainRuntimeLogs]. No callback pointer crosses the boundary, so nothing
     * can dangle across a teardown.
     */
    fun initRuntimeLoggingBuffered(envFilter: String? = null): Int =
        CoreRuntimeBridge.initLoggingBuffered(envFilter)

    /** Drain buffered runtime log lines. Empty unless buffered mode is installed. */
    fun drainRuntimeLogs(): List<String> = CoreRuntimeBridge.drainLogs()

    /** Runtime log lines dropped because the ring buffer was full. */
    fun runtimeDroppedLogLines(): Long = CoreRuntimeBridge.droppedLogLines()

    /** Tear the runtime log subscriber down. */
    fun shutdownRuntimeLogging(): Int = CoreRuntimeBridge.shutdownLogging()

    /**
     * Spin the fusion pipeline up before the first sample arrives, so the
     * first window closes on schedule rather than one window late.
     */
    fun ensureRuntimePipeline() {
        coreRuntime?.ensurePipeline()
    }

    /**
     * Advance the pipeline clock to [nowMs]. Returns an HSI window JSON when
     * one closed on this tick, null otherwise.
     *
     * Only needed by hosts driving the runtime manually; normal collection
     * ticks itself.
     */
    fun tick(nowMs: Long = System.currentTimeMillis()): String? {
        val hsi = coreRuntime?.tick(nowMs)
        coreRuntime?.drainHsi() // see [tickAll]
        // A host-driven tick is the only clock a behavior-only session has, and
        // its window would otherwise never reach [onStateUpdate] — the native
        // callback does not fire for it. Deduplicated by `hsi_id`, so this is
        // safe alongside that callback.
        if (!hsi.isNullOrEmpty()) deliverHsiWindow(hsi)
        return hsi
    }

    /**
     * Consent-gate one completed HSI window and fan it out to [onHSIUpdate] /
     * [onStateUpdate], the session buffer, and the session engine.
     *
     * Shared by every producer — the native callback, [tick], [tickAll],
     * [flushPending] — so they all obey the same consent rule and the same
     * dedup. Before this was factored out only the native callback fed the
     * streams, so a host that ticked explicitly (which §6.1 of the mobile host
     * guide requires for the whole session, since `push_behavior` does not
     * advance the clock) saw `onStateUpdate` stay silent for every window its
     * own loop drained.
     */
    private fun deliverHsiWindow(hsiJson: String) {
        // Any collection consent, not biosignals alone: see [HsiConsentGate].
        val allowed = ai.synheart.core.core.HsiConsentGate.allows(
            consentEffectiveStateTyped(),
            consentModule?.current(),
        )
        if (!allowed) return
        // A window completed by a per-event push arrives twice — once via the
        // native callback and once as an ingest/tick return value. Drop the
        // repeat so subscribers and the session buffer see it once.
        if (!hsiDeduper.shouldDeliver(hsiJson)) return
        _hsiJsonFlow.value = hsiJson
        synchronized(sessionHsiWindows) { sessionHsiWindows.add(hsiJson) }

        // Bridge HSI metrics to session engine
        val sid = activeMainSessionId
        if (sid != null && sessionModule != null) {
            try {
                val parsed = org.json.JSONObject(hsiJson)
                val metricsMap = mutableMapOf<String, Any>()
                parsed.keys().forEach { key ->
                    parsed.opt(key)?.let { metricsMap[key] = it }
                }
                sessionModule?.ingestHsiMetrics(metricsMap)
            } catch (_: Exception) {}
        }
    }

    /**
     * Fan a `tick_all` / `flush_pending` JSON array out to the HSI streams.
     *
     * Both return an array of HSI documents rather than the single document
     * [tick] returns. Each is re-encoded rather than passed as a parsed object
     * because the delivery path is string-based end to end — the deduper reads
     * `meta.ids.hsi_id` off the raw text and [HSIState] keeps it as `rawJson`.
     */
    private fun deliverHsiArray(arrayJson: String?) {
        if (arrayJson.isNullOrEmpty()) return
        val windows = try {
            org.json.JSONArray(arrayJson)
        } catch (e: Exception) {
            SynheartLogger.log("[Synheart] tick_all/flush_pending returned unparseable JSON: ${e.message}")
            return
        }
        for (i in 0 until windows.length()) {
            windows.optJSONObject(i)?.let { deliverHsiWindow(it.toString()) }
        }
    }

    /** Last computed feature vector as JSON, or null. */
    fun lastFeatures(): String? = coreRuntime?.lastFeatures()

    // ══════════════════════════════════════════════════════════════════ //
    // Session history and orphan cleanup                                 //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Upper bound on HSI windows retained in memory for the active session.
     * The durable record lives in the runtime's storage — read it back with
     * [getHSIWindows].
     */
    const val MAX_SESSION_HSI_WINDOWS: Int = 2000

    /** Upper bound on wear samples retained in memory for the active session. */
    const val MAX_SESSION_WEAR_SAMPLES: Int = 5000

    private val sessionHsiWindows = ai.synheart.core.core.BoundedBuffer<String>(
        MAX_SESSION_HSI_WINDOWS,
    )

    /**
     * Suppresses HSI windows that reach the SDK twice — once from the native
     * callback and once as a batch-ingest return value.
     */
    private val hsiDeduper = ai.synheart.core.core.HsiDeliveryDeduper()

    /** All sessions the runtime has on record. Empty when the runtime is absent. */
    fun listSessions(): List<SessionRecord> = listLocalSessions()

    /**
     * Mark a stranded `state='active'` session as closed without going through
     * the normal stop-session lifecycle. Returns true on success (or when the
     * session was already closed).
     *
     * Used by [sweepOrphanSessions]; prefer that helper unless you know
     * exactly which session id to close.
     */
    fun closeOrphanSession(sessionId: String): Boolean =
        coreRuntime?.closeOrphanSession(sessionId) ?: false

    /**
     * Close every `state='active'` session that started longer than
     * [olderThanMs] ago. Returns the number actually closed.
     *
     * Call once on app start to clean up sessions the host failed to finalize
     * cleanly (force-kill mid-session, OS reclaim, sudden reboot). Without
     * this they accumulate in [listSessions] as eternally-active and pollute
     * downstream summaries and histories.
     *
     * The 6-hour default is generous for app sessions (typical ones are
     * minutes) and avoids racing a session the user just started and
     * backgrounded briefly.
     */
    fun sweepOrphanSessions(olderThanMs: Long = 6 * 60 * 60 * 1000L): Int {
        val sessions = listSessions()
        if (sessions.isEmpty()) return 0
        val cutoffMs = System.currentTimeMillis() - olderThanMs
        val orphans = sessions.filter { it.isActive && it.startUtc > 0 && it.startUtc < cutoffMs }
        if (orphans.isEmpty()) return 0
        SynheartLogger.log(
            "[Synheart] sweepOrphanSessions: closing ${orphans.size} stranded " +
                "session(s) older than ${olderThanMs / 3_600_000}h",
        )
        var closed = 0
        for (s in orphans) {
            try {
                if (closeOrphanSession(s.sessionId)) closed += 1
            } catch (e: Exception) {
                SynheartLogger.log(
                    "[Synheart] sweepOrphanSessions: closeOrphanSession(${s.sessionId}) threw: $e",
                )
            }
        }
        return closed
    }

    /**
     * HSI windows produced during the active session, oldest first. Capped at
     * [MAX_SESSION_HSI_WINDOWS]; older entries are evicted silently because
     * the durable copy lives in runtime storage.
     */
    fun getSessionHsiWindows(): List<String> = sessionHsiWindows.snapshot()

    /** True while a collection session is running. */
    val isSessionRunning: Boolean
        get() = currentSessionHandle != null || (coreRuntime?.isRunning() ?: false)

    // ══════════════════════════════════════════════════════════════════ //
    // Sensor push                                                        //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Push one R-R interval in milliseconds.
     *
     * [provider] tags the source for the multi-source priority resolver, so a
     * chest strap and a watch feeding the same metric can be ranked rather
     * than interleaved.
     */
    fun pushRr(tsMs: Long, rrMs: Double, provider: String = "default_sensor") {
        coreRuntime?.pushRr(tsMs, rrMs, provider)
    }

    /**
     * Push a burst of R-R intervals that arrived in one sensor notification.
     *
     * [order] is 0 for oldest-first (the BLE Heart Rate Measurement
     * convention) and 1 for newest-first. Prefer this over a loop of [pushRr]:
     * pushing the burst in one call preserves the inter-beat timing that
     * per-sample pushes lose, which is what RMSSD is computed from.
     */
    fun pushRrBatch(
        anchorTsMs: Long,
        rrMs: DoubleArray,
        order: Int = 0,
        provider: String = "default_sensor",
    ) {
        coreRuntime?.pushRrBatch(anchorTsMs, rrMs, order, provider)
    }

    /**
     * Push a heart-rate sample in BPM, with provider attribution.
     *
     * Routed through `ingest_batch` as a single-event batch rather than the
     * bare `push_hr` FFI, for two reasons that both matter on a phone:
     *
     * * `ingest_batch` is the **only** path in core-runtime that registers a
     *   source in `meta.provenance.sources`. A sample pushed through `push_hr`
     *   moves the axes but never appears in provenance, so the physiological
     *   modality reads absent while the rate is visibly grounded.
     * * It carries [provider], which the direct FFI cannot, and the provider
     *   table is what decides the tier and the signal kinds registered.
     *
     * Use a provider the runtime knows. `ble_hrm` is Tier 1 and routes into
     * the breathing detector's Tier-1 series — never claim it for anything
     * that is not a real true-RR strap. `sdk_wear` is Tier 3 and registers
     * `hr`; `default_sensor` is also Tier 3 but has **no row in the signal
     * table**, so it registers nothing and blinds modality derivation. The
     * default here is therefore `sdk_wear`.
     */
    fun pushWearHr(tsMs: Long, bpm: Double, provider: String = "sdk_wear") {
        ingestSingleEvent(
            org.json.JSONObject()
                .put("type", "hr")
                .put("ts_ms", tsMs)
                .put("bpm", bpm)
                .put("provider", provider),
        )
    }

    /**
     * Serialize one sensor event and hand it to `ingest_batch`. When the batch
     * completes a window the result is delivered through the same deduped,
     * consent-gated path the native callback uses, so `onStateUpdate` and the
     * session buffer both see it exactly once.
     */
    private fun ingestSingleEvent(event: org.json.JSONObject) {
        val runtime = coreRuntime ?: return
        // The offset in force at the sample, not now (runtime 0.42+): a sample
        // from before a DST change or a flight files under its own local day.
        if (event.has("ts_ms") && !event.has("utc_offset_min")) {
            event.put("utc_offset_min", CoreRuntimeBridge.utcOffsetMinAt(event.getLong("ts_ms")))
        }
        val hsi = runtime.ingestBatch(org.json.JSONArray().put(event).toString(), System.currentTimeMillis())
        if (!hsi.isNullOrEmpty()) deliverHsiWindow(hsi)
    }

    /** Push a 3-axis accelerometer sample. */
    fun pushAccel(tsMs: Long, x: Double, y: Double, z: Double) {
        coreRuntime?.pushAccel(tsMs, x, y, z)
    }

    /**
     * Push one sample from a wrist-worn accelerometer (a watch), in g with
     * gravity included, stamped with the sensor's own sample time. Kept apart
     * from the device's motion; a no-op on a runtime without the symbol.
     */
    fun pushWristAccel(tsMs: Long, x: Double, y: Double, z: Double) {
        coreRuntime?.pushWristAccel(tsMs, x, y, z)
    }

    /**
     * Push one sample from a body-worn accelerometer, in g, with the placement
     * it was worn at. A no-op on a runtime without the symbol.
     */
    fun pushWornAccel(
        tsMs: Long,
        x: Double,
        y: Double,
        z: Double,
        placement: ai.synheart.core.models.AccelPlacement,
    ) {
        coreRuntime?.pushWornAccel(tsMs, x, y, z, placement.code)
    }

    /** Push vendor-derived HRV metrics the wearable already computed. */
    fun pushVendorHrv(
        tsMs: Long,
        rmssdMs: Double,
        sdnnMs: Double,
        stress: Double,
        recovery: Double,
    ) {
        coreRuntime?.pushVendorHrv(tsMs, rmssdMs, sdnnMs, stress, recovery)
    }

    /** Push vendor-derived vitals (SpO2 %, respiration rate). */
    fun pushVendorVitals(tsMs: Long, spo2: Double, respiration: Double) {
        coreRuntime?.pushVendorVitals(tsMs, spo2, respiration)
    }

    /**
     * Record a touch interaction. Interaction alone is enough to produce an
     * HSI digital axis, so this is worth wiring even with no wearable present.
     */
    fun pushBehaviorTouch(tsMs: Long = System.currentTimeMillis(), value: Double = 1.0) {
        coreRuntime?.pushBehavior(
            tsMs,
            ai.synheart.core.modules.behavior.RuntimeBehaviorEvent.INPUT.code,
            value,
        )
    }

    /** Record a received notification. */
    fun pushBehaviorNotificationReceived(
        tsMs: Long = System.currentTimeMillis(),
        value: Double = 1.0,
    ) {
        coreRuntime?.pushBehavior(
            tsMs,
            ai.synheart.core.modules.behavior.RuntimeBehaviorEvent.NOTIFICATION.code,
            value,
        )
    }

    /**
     * Ingest a pre-built batch of samples. Returns the runtime's result JSON,
     * which carries any HSI window the batch completed.
     */
    fun ingestBatch(batchJson: String, nowMs: Long = System.currentTimeMillis()): String? =
        coreRuntime?.ingestBatch(batchJson, nowMs)

    // ══════════════════════════════════════════════════════════════════ //
    // Mobile host surface — engine 0.16.0                                  //
    //                                                                     //
    // The typed path and the lifecycle calls a mobile host has to drive.  //
    // Every one degrades when the vendored runtime predates the symbol;   //
    // [mobileHostAbiSupport] says which do anything on this device.       //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Which mobile-host ABI calls the loaded native runtime exports.
     *
     * A binding existing in this SDK is not the same as the call working on
     * the device: the vendored runtime is a pinned artifact and lags the source
     * tree. Every `false` entry is a call that silently no-ops (or returns
     * `null`) — drive a capability table off this rather than assuming, and
     * re-vendor with `synheart install runtime` to close a gap.
     *
     * Empty when the native runtime is not loaded at all.
     */
    val mobileHostAbiSupport: Map<String, Boolean>
        get() = coreRuntime?.mobileHostAbiSupport ?: emptyMap()

    /**
     * Whether the loaded runtime can take rich behavior events. Check this
     * before choosing between the windowed-summary path and the per-keystroke
     * legacy path — the two must never both run for the same keystrokes.
     */
    val supportsRichBehaviorEvents: Boolean
        get() = coreRuntime?.supportsRichBehaviorEvents ?: false

    /**
     * Push a typed behavior event carrying its full payload.
     *
     * `true` accepted, `false` rejected, `null` when the loaded runtime does
     * not export `synheart_core_push_behavior_event` — a `null` means "this
     * build cannot take rich events", not "the event was bad".
     *
     * **Do not double-count.** If you send a windowed `Typing` summary, do not
     * also push the raw keystrokes that produced it: the engine counts both and
     * every rate feature roughly doubles.
     */
    fun pushBehaviorEvent(event: ai.synheart.core.models.BehaviorEventInput): Boolean? =
        coreRuntime?.pushBehaviorEvent(event.toJson().toString())

    /**
     * Push one privacy-preserving context event — keyboard, pointer or shortcut.
     *
     * The **only** source of `context.deviation.*`, and therefore of Cognitive
     * Load's friction index. A host pushing rich behaviour events but no
     * context events leaves `pause_elevation`, `err_elevation` and
     * `scroll_deviation` structurally zero on every window.
     *
     * A *second* channel, not an alternative to [pushBehaviorEvent]: different
     * buffers, different consumers, so one event on each per user action is not
     * a double count. **Keyboard events must come from the host's text layer**
     * via [ai.synheart.core.models.ContextEventInput.textChange], sent for both
     * directions — `err_rate` is `N_corr / N_key`.
     *
     * `true` accepted, `false` rejected, `null` symbol absent. A `false` most
     * often means the runtime was built without the `app-context` cargo
     * feature, which compiles the call as an inert stub that always returns 1.
     */
    fun pushContextEvent(event: ai.synheart.core.models.ContextEventInput): Boolean? =
        coreRuntime?.pushContextEvent(event.toJson().toString())

    /**
     * Push a raw context-event payload. Escape hatch for a shape this SDK's
     * [ai.synheart.core.models.ContextEventInput] does not model yet. Prefer
     * the typed call: the wire form is an externally-tagged Rust enum, a payload
     * that does not parse buffers nothing, and the failure is indistinguishable
     * from a runtime built without the context feature.
     */
    fun pushContextEventJson(event: org.json.JSONObject): Boolean? =
        coreRuntime?.pushContextEvent(event.toString())

    /**
     * Declare which application is in the foreground.
     *
     * The call that gives the engine an app identity at all. Without it the
     * runtime's `current_app` stays `None`, `None` resolves to the `Unknown`
     * app category, and `Unknown`'s interpretation-mask row is **all zeros** —
     * CFI / Cognitive Load, Stress `B`, Mental Fatigue `B` and Focus's
     * deviation sub-terms all read `0` for a person who was working the whole
     * time. The SDK runs a 30 s heartbeat of this for you; call it directly
     * only for a source the SDK does not have. Repeats are steady-state
     * observations, not switches.
     */
    fun pushAppForeground(app: String, tsMs: Long = System.currentTimeMillis()): Boolean? =
        pushBehaviorEvent(ai.synheart.core.models.BehaviorEventInput.appForeground(tsMs, app))

    /**
     * Score today's accumulated Strain and attach it to the next HSI frame.
     *
     * Returns the score JSON, or `null` when the symbol is absent **or** the day
     * has nothing scorable yet. The second case is normal.
     *
     * The engine closes each local day itself at the first input of the next,
     * so call this before the person's local midnight, from a running session.
     * After midnight, [attachClosedDayStrain] scores the day that just closed.
     */
    fun attachStrainScore(): String? = coreRuntime?.attachStrainScoreJson()

    /**
     * Push a GPS-derived ground speed sample in **m/s** — the high-confidence
     * input for `locomotion_state`. Ordering does not matter: speed is drained
     * by window range and reduced to a median.
     */
    fun pushSpeed(tsMs: Long, speedMps: Double) {
        coreRuntime?.pushSpeed(tsMs, speedMps)
    }

    /**
     * Declare where the accelerometer physically sits.
     *
     * The four kinematic heads withhold entirely under
     * [ai.synheart.core.models.AccelPlacement.UNKNOWN], and only `POCKET` and
     * `WAIST` are inside the validated envelope. Placement on a phone is
     * dynamic — re-declare it as it changes rather than setting it once.
     */
    fun setAccelPlacement(placement: ai.synheart.core.models.AccelPlacement) {
        coreRuntime?.setAccelPlacement(placement.code)
    }

    /**
     * Declare the window containing [tsMs] to be a rest window.
     *
     * Composite definition: screen off for ≥ 2 min **and** no interaction
     * **and** low motion, with a wall-clock sleep window as an override.
     * Screen-off alone is not rest.
     *
     * One-shot: call it once per rest *window*, not once when a break begins.
     * Without it Focus is never zeroed on a break and Capacity never takes the
     * recovery path, so break windows score as engaged.
     */
    fun declareRestWindow(tsMs: Long) {
        coreRuntime?.declareRestWindow(tsMs)
    }

    /**
     * Drain every completed window as a JSON array, oldest first.
     *
     * Prefer this to [tick] after any gap — `tick` polls a single window, so a
     * backgrounded stretch silently skips the windows it spanned. `null` when
     * the runtime predates `synheart_core_tick_all`; fall back to [tick] in
     * that case rather than assuming there were no windows.
     *
     * Every window it drains is also delivered through [onHSIUpdate] /
     * [onStateUpdate], so a host running its own tick loop does not have to
     * parse the return value to keep the documented streams alive.
     */
    fun tickAll(nowMs: Long = System.currentTimeMillis()): String? {
        val json = coreRuntime?.tickAll(nowMs)
        // In buffered mode the runtime queued these same windows for the drain
        // pump; take them now so they reach the streams in this call rather
        // than up to a drain interval later (deduplicated by `hsi_id` either way).
        coreRuntime?.drainHsi()
        deliverHsiArray(json)
        return json
    }

    /**
     * Emit every window still held by the lateness budget.
     *
     * Call on backgrounding and at session end, or up to one budget's worth of
     * windows is stranded forever. Same array shape as [tickAll], and likewise
     * delivered to the streams; `null` when the symbol is absent.
     */
    fun flushPending(nowMs: Long = System.currentTimeMillis()): String? {
        val json = coreRuntime?.flushPending(nowMs)
        coreRuntime?.drainHsi() // see [tickAll]
        deliverHsiArray(json)
        return json
    }

    /**
     * Score the local day the engine closed last and attach it to the next
     * frame: `{local_date, start_ms, end_ms, strain}`. The engine closes each
     * local day itself at the first input of the next, so call this once a day
     * after local midnight, once that day's vendor dailies (steps) are pushed
     * with [srmPushWearableDaily]. `null` before any day has closed or when
     * the closed day has nothing to score.
     */
    fun attachClosedDayStrain(): String? = coreRuntime?.attachClosedDayStrainJson()

    /**
     * Report whether keyboard and pointer/touch capture is running, from
     * [tsMs] (default now) on. A still window counts as rest — and teaches the
     * resting heart rate and HRV — only while capture is reported running.
     *
     * The SDK reports its own in-app capture automatically
     * (`BehaviorConfig.reportInputCapture`). Call this yourself only when the
     * host captures input outside the app (a system keyboard), with that
     * automatic report turned off. A level: it holds across sessions. `true`
     * when accepted.
     */
    fun setInputCapture(running: Boolean, tsMs: Long = System.currentTimeMillis()): Boolean =
        coreRuntime?.setInputCapture(running, tsMs) ?: false

    /**
     * Report whether a call is on, from [tsMs] (default now) on, as the OS
     * microphone or camera indicator shows it. A level, like
     * [setInputCapture]. Report the current state again after initialize.
     */
    fun setCallActive(active: Boolean, tsMs: Long = System.currentTimeMillis()): Boolean =
        coreRuntime?.setCallActive(active, tsMs) ?: false

    /**
     * Push a batch of typed inputs in the runtime's input envelope, a JSON
     * array of `{at_ms, utc_offset_min, provider, body}`. Returns the batch's
     * account as JSON (`accepted`, `regressions`, `late`, `invalid`,
     * `not_stored`, `malformed`, `not_permitted`). Interaction inputs sent
     * here skip the digital-behaviour axes, which read the behaviour-event
     * push: send each interaction one way only.
     */
    fun pushInputsJson(inputsJson: String): String? = coreRuntime?.pushInputsJson(inputsJson)

    /**
     * Export per-head session state — Capacity, Mental Fatigue, Stress, Valence
     * and the context engine. Persist once per emitted window and on
     * background/terminate.
     */
    fun exportSessionState(): String? = coreRuntime?.exportSessionState()

    /**
     * Restore session state. **Must run before the first tick** — window 1
     * writes each head's state slot, so a later restore is overwritten by a
     * cold window. `true` success, `false` rejected, `null` symbol absent.
     */
    fun loadSessionState(json: String): Boolean? = coreRuntime?.loadSessionState(json)

    /**
     * The comparability key. Persist it beside any cached score: a score
     * computed under a different `config_id` is not comparable to a new one.
     */
    fun configId(): String? = coreRuntime?.configId()

    /** Most recent human-state vector as JSON, or `null` before the first window has closed. */
    fun lastHsv(): String? = coreRuntime?.lastHsv()

    // ══════════════════════════════════════════════════════════════════ //
    // Personalization — task, focus, workout                              //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Tell the engine what the user is doing, so Stage-5 confidence modulation
     * can account for it (mid-workout [TaskType.MOVEMENT] dampens cognitive
     * head confidence).
     */
    fun setTaskType(taskType: TaskType) {
        coreRuntime?.setTaskType(taskType.discriminant)
    }

    /** The active task type, or [TaskType.UNKNOWN] when none is set. */
    fun currentTaskType(): TaskType =
        TaskType.fromDiscriminant(coreRuntime?.currentTaskType() ?: 0)

    /** Grade the cognitive load of the active [TaskType.FOCUS] task. */
    fun setFocusKind(focusKind: FocusKind) {
        coreRuntime?.setFocusKind(focusKind.discriminant)
    }

    /** The active focus kind, or [FocusKind.UNKNOWN] when none is set. */
    fun currentFocusKind(): FocusKind =
        FocusKind.fromDiscriminant(coreRuntime?.currentFocusKind() ?: 0)

    /**
     * Push a completed workout window. [vendorStrain] / [vendorRecovery] are
     * optional; pass [Double.NaN] when the vendor supplied neither.
     */
    fun pushWorkoutEvent(
        startMs: Long,
        endMs: Long,
        workoutKind: Int,
        vendorStrain: Double = Double.NaN,
        vendorRecovery: Double = Double.NaN,
    ) {
        coreRuntime?.pushWorkoutEvent(startMs, endMs, workoutKind, vendorStrain, vendorRecovery)
    }

    /** Discriminant of the workout kind the engine currently considers active. */
    fun currentWorkoutKind(): Int = coreRuntime?.currentWorkoutKind() ?: -1

    /** Full personalization context as JSON — task, focus, workout, explanation trace. */
    fun personalizationContextJson(): String? = coreRuntime?.personalizationContextJson()

    /**
     * Convert an epoch-millisecond timestamp to its UTC epoch-day index.
     *
     * No runtime call keys on this since runtime 0.42: daily values take the
     * person's local date (see [srmPushWearableDaily]). It is not a
     * `wake_calendar_date` either, which is the local date: use
     * [localEpochDay] for that. The two differ for part of every day in any
     * zone off UTC.
     */
    fun epochDayFor(timestampMs: Long = System.currentTimeMillis()): Int =
        (timestampMs / 86_400_000L).toInt()

    /**
     * Write one night's or day's value of a daily [metric] into the personal
     * baselines — the path historical import uses. After a batch, call
     * [srmRefreshWearableReference] so the next window reads the new reference.
     *
     * [metric] is one of [DailyMetric] (the unit is in the name, e.g.
     * [DailyMetric.SLEEP_DURATION_S] in seconds). [provider] names the source
     * (`"health_connect"`, `"whoop"`). [date] is the person's local date; a
     * night belongs to the date the person woke on. [vendorSummary] is true
     * for a provider's daily summary, false for a value computed from raw
     * samples. Writing a date again replaces it.
     *
     * Returns `0`; `1004` for an unknown metric; `5002` for a value outside the
     * metric's plausible bounds or a stream the person has not permitted (not
     * stored); `-1` with no runtime. Builds the engine pipeline first, so a
     * push with no session running is stored.
     */
    fun srmPushWearableDaily(
        provider: String,
        metric: String,
        date: LocalDate,
        value: Double,
        vendorSummary: Boolean = true,
    ): Int = coreRuntime?.srmPushWearableDaily(
        provider,
        metric,
        date.year,
        date.monthValue,
        date.dayOfMonth,
        value,
        vendorSummary,
    ) ?: -1

    /**
     * Rebuild the wearable reference from the daily values of the local dates
     * before [asOf] (default: today, local), and hand it to the state heads.
     * Call once a day after [srmPushWearableDaily]. Returns `0`, `1004`,
     * `1002` (busy), `-1` (no pipeline), or `null` without the call.
     */
    fun srmRefreshWearableReference(asOf: LocalDate = LocalDate.now()): Int? =
        coreRuntime?.srmRefreshWearableReference(asOf.year, asOf.monthValue, asOf.dayOfMonth)

    /**
     * Declare what kind of day [date] is, so the personal baselines key
     * behaviour by day type: `0` workday, `1` free day, `2` leave, `3` sick,
     * `4` travel, `5` on-call. Sick, leave and travel days teach a separate
     * side reference, so an illness or a holiday never becomes the person's
     * normal. Returns `0`, `1004`, `-1`, or `null`.
     */
    fun srmSetDayType(date: LocalDate, dayType: Int): Int? =
        coreRuntime?.srmSetDayType(date.year, date.monthValue, date.dayOfMonth, dayType)

    /**
     * Forget part of the personal baselines at the person's request, e.g.
     * `{"scope":"everything"}` or `{"scope":"daily_values","from":"2026-10-01","to":"2026-10-07"}`.
     * The runtime re-seals what remains; snapshots the host exported earlier
     * are the host's to delete. Returns `0`, `1` (bad scope), `1002` (busy),
     * `-1` (no pipeline), or `null` without the call.
     */
    fun forgetBaselines(scopeJson: String): Int? = coreRuntime?.srmForgetBaselines(scopeJson)

    /** Personal-baseline events since the last call, oldest first, as a JSON array. Device-only. */
    fun drainBaselineEventsJson(): String? = coreRuntime?.srmDrainEventsJson()

    /**
     * Whether this host feeds the personal baselines what they need, judged at
     * [nowMs]. Act on every requirement whose `status` is `unmet`. Meant for a
     * developer screen, not for users.
     */
    fun baselineRequirementsJson(nowMs: Long = System.currentTimeMillis()): String? =
        coreRuntime?.baselineRequirementsJson(nowMs)

    /**
     * The Recovery Score's personal baselines: overnight RMSSD and resting HR
     * with the runtime's confidence in each. Read it after
     * [srmRefreshWearableReference]. Null until both have a reference; pass
     * null on [RecoveryScoreInput.baselines] then. Its [BaselineRefs.maturity]
     * is the Readiness input's `baselineMaturity`.
     */
    fun dailyBaselineRefs(): BaselineRefs? =
        coreRuntime?.dailyBaselineRefsJson()
            ?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { BaselineRefs.fromJson(JSONObject(it)) }.getOrNull() }

    /**
     * The Sleep Score's personal baselines (midpoint, overnight HR, deep and
     * REM minutes). Read it after [srmRefreshWearableReference] and pass it on
     * [SleepScoreInput.baselines]; without it the score stays in cold start.
     */
    fun dailySleepBaselines(): SleepBaselines? =
        coreRuntime?.dailySleepBaselinesJson()
            ?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { SleepBaselines.fromJson(JSONObject(it)) }.getOrNull() }

    /** What the personal baselines know, as JSON. Device-only. */
    fun baselineProfileJson(): String? = coreRuntime?.baselineProfileJson()

    /** The person's rhythm of active use, as JSON (the literal `null` before any active minute). */
    fun baselineRhythmJson(): String? = coreRuntime?.baselineRhythmJson()

    /** Which windows taught the personal baselines on the local [date], as JSON. */
    fun baselineWindowDigestJson(date: LocalDate): String? =
        coreRuntime?.baselineWindowDigestJson(date.year, date.monthValue, date.dayOfMonth)

    /**
     * Register an episode direction (a weighted combination of one family's
     * metrics). Directions persist with the baselines; register them at every
     * start. Returns the direction's key as JSON, or `null` when refused.
     */
    fun registerBaselineDirection(directionJson: String): String? =
        coreRuntime?.srmRegisterDirection(directionJson)

    /** Start a new rest block at [tsMs] (default now). Returns `0`, `1002`, `-1`, or `null`. */
    fun beginBaselineRestBlock(tsMs: Long = System.currentTimeMillis()): Int? =
        coreRuntime?.baselineBeginRestBlock(tsMs)

    // ══════════════════════════════════════════════════════════════════ //
    // Scores — sleep, recovery, readiness                                 //
    // ══════════════════════════════════════════════════════════════════ //

    /** Compute a sleep score from a typed input. Null when the runtime declines. */
    fun computeSleepScore(input: SleepScoreInput): SleepScoreResult? =
        coreRuntime?.sleepScoreComputeJson(input.toJsonString())
            ?.let { runCatching { SleepScoreResult.fromJsonString(it) }.getOrNull() }

    /** Raw JSON form of [computeSleepScore], for hosts that forward the payload verbatim. */
    fun computeSleepScoreJson(inputJson: String): String? =
        coreRuntime?.sleepScoreComputeJson(inputJson)

    /** [computeSleepScoreJson] tagged with a correlation id for cross-service tracing. */
    fun computeSleepScoreJsonTraced(inputJson: String, correlationId: String): String? =
        coreRuntime?.sleepScoreComputeJsonTraced(inputJson, correlationId)

    /** The last sleep score the runtime computed, as JSON. */
    fun lastSleepScoreJson(): String? = coreRuntime?.lastSleepScoreJson()

    /**
     * Attach a batch sleep-score result for its night. It feeds the 7-night
     * median (each night counted once, however often it is attached) and is
     * queued for upload at once as a daily snapshot under [wakeCalendarDate]:
     * the night's local wake date as days since 1970-01-01
     * (`LocalDate.toEpochDay()`, or [localEpochDay]). Without it the night is
     * counted but not queued for upload. No session or live frame is needed.
     *
     * Emitted frames no longer carry the sleep score (runtime 0.50.0), so keep
     * the result of [computeSleepScore], or read [drainDailySnapshots], to
     * show it. Attaching the same night again replaces its queued score until
     * it is sent; once sent, the night is not sent again. After a background
     * attach, call `Synheart.ingestion.flushIfEligible()` so the snapshot
     * leaves before the process ends.
     *
     * Returns true when the runtime accepted the result. False when the SDK is
     * not initialized, the runtime could build no pipeline (code `-1`), or the
     * result is not one the runtime accepts (code `-2`).
     */
    @JvmOverloads
    fun attachSleepScore(result: SleepScoreResult, wakeCalendarDate: Int? = null): Boolean =
        attachSleepScoreJson(CoreRuntimeBridge.sleepScoreAttachJson(result, wakeCalendarDate))

    /**
     * Raw-JSON form of [attachSleepScore]. Include `wake_calendar_date` in
     * [resultJson] for the night to be queued for upload.
     */
    fun attachSleepScoreJson(resultJson: String): Boolean =
        coreRuntime?.attachSleepScoreJson(resultJson) == 0

    /**
     * The local calendar date of [timestampMs] in [zone] as days since
     * 1970-01-01: the encoding of every `wake_calendar_date`. A night belongs
     * to the date the person woke on, so pass the wake time. Unlike
     * [epochDayFor], which counts UTC days, this is the person's own date in
     * every time zone.
     */
    @JvmOverloads
    fun localEpochDay(
        timestampMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Int = Instant.ofEpochMilli(timestampMs).atZone(zone).toLocalDate().toEpochDay().toInt()

    /** Compute a recovery score from a typed input. */
    fun computeRecoveryScore(input: RecoveryScoreInput): RecoveryScoreResult? =
        coreRuntime?.recoveryScoreComputeJson(input.toJsonString())
            ?.let { runCatching { RecoveryScoreResult.fromJsonString(it) }.getOrNull() }

    /** Raw JSON form of [computeRecoveryScore]. */
    fun computeRecoveryScoreJson(inputJson: String): String? =
        coreRuntime?.recoveryScoreComputeJson(inputJson)

    /** [computeRecoveryScoreJson] tagged with a correlation id. */
    fun computeRecoveryScoreJsonTraced(inputJson: String, correlationId: String): String? =
        coreRuntime?.recoveryScoreComputeJsonTraced(inputJson, correlationId)

    /**
     * Pin today's recovery score (0..100) so readiness picks it up without
     * recomputing. Returns true on success.
     */
    fun attachRecoveryScoreToday(score: Int): Boolean =
        coreRuntime?.attachRecoveryScoreToday(score) == 0

    /** Clear today's pinned recovery score. Returns true on success. */
    fun clearRecoveryScoreToday(): Boolean =
        coreRuntime?.clearRecoveryScoreToday() == 0

    // ── Uploading daily scores ─────────────────────────────────────────
    //
    // The compute calls are stateless: the score stays on the device. The
    // attach calls queue it for upload at once as a daily snapshot of its
    // own, under a `daily` window spanning its local day (runtime 0.50.0). No
    // session or emitted window is needed, and frames no longer carry these
    // scores. Attaching a day again replaces its queued score until it is
    // sent, and a sent day is not sent again. After a background attach,
    // flush (`Synheart.ingestion.flushIfEligible()`). Keep the returned
    // result, or drain the snapshots ([drainDailySnapshots]), to show it.

    /**
     * Whether the runtime can queue a Recovery Score for upload
     * ([attachRecoveryScore]). False without a runtime, or on one built
     * without the physiological feature set.
     */
    val attachRecoveryScoreAvailable: Boolean
        get() = coreRuntime?.attachRecoveryScoreJsonAvailable ?: false

    /** Whether the runtime can queue a Readiness Score for upload ([attachReadinessScore]). */
    val attachReadinessScoreAvailable: Boolean
        get() = coreRuntime?.attachReadinessScoreJsonAvailable ?: false

    /**
     * Compute the Recovery Score for the night in [input]
     * ([RecoveryScoreInput.tonight]'s `wakeCalendarDate`) and queue it for
     * upload as that day's daily snapshot. Returns the same result
     * [computeRecoveryScore] would.
     *
     * Null when the runtime isn't ready or can't queue it (see
     * [attachRecoveryScoreAvailable]), or when the night has no overnight
     * HR/HRV and the score abstains. Does not feed personalization; that is
     * [attachRecoveryScoreToday].
     */
    fun attachRecoveryScore(input: RecoveryScoreInput): RecoveryScoreResult? =
        coreRuntime?.attachRecoveryScoreJson(input.toJsonString())
            ?.takeIf { it.isNotEmpty() && it != "null" }
            ?.let { runCatching { RecoveryScoreResult.fromJsonString(it) }.getOrNull() }

    /**
     * Compute the Readiness Score for the day in [input]
     * ([ReadinessScoreInput.wakeCalendarDate], today when null) and queue it
     * for upload as that day's daily snapshot. Returns the same result
     * [computeReadinessScore] would, or null when the runtime isn't ready or
     * can't queue it (see [attachReadinessScoreAvailable]).
     */
    fun attachReadinessScore(input: ReadinessScoreInput): ReadinessScoreResult? =
        coreRuntime?.attachReadinessScoreJson(input.toJsonString())
            ?.takeIf { it.isNotEmpty() && it != "null" }
            ?.let { runCatching { ReadinessScoreResult.fromJsonString(it) }.getOrNull() }

    /**
     * Whether the runtime can hand over its daily snapshots
     * ([drainDailySnapshots], runtime 0.51.0 and later).
     */
    val drainDailySnapshotsAvailable: Boolean
        get() = coreRuntime?.drainDailySnapshotsAvailable ?: false

    /**
     * Every daily snapshot built since the last call, oldest first.
     *
     * Each sleep, recovery and readiness attach, and each closed day's strain,
     * builds an HSI snapshot carrying that one score under a `daily` window
     * spanning its local day (`meta.snapshot_type` `DAILY`). No frame, state
     * stream, local timeline or space share carries it: this is how a host
     * keeps daily scores in its own history. They are the same documents the
     * upload queue receives, whether or not upload is set up or cloud upload
     * consent granted.
     *
     * A snapshot's `meta.ids.hsi_id` is fixed by the person, the score and the
     * day, so store them by that id: attaching a day again yields the same id,
     * which replaces the earlier copy. Drain after each attach, or once after
     * a backfill. The runtime holds at most 512 in memory (the oldest dropped
     * past that); a local data wipe, a subject change or a logout discards
     * undrained ones.
     *
     * Empty when there is none, the SDK is not initialized, or the runtime
     * predates the call (see [drainDailySnapshotsAvailable]).
     */
    fun drainDailySnapshots(): List<JSONObject> {
        val json = coreRuntime?.drainDailySnapshotsJson() ?: return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    /** Compute a readiness score from a typed input. */
    fun computeReadinessScore(input: ReadinessScoreInput): ReadinessScoreResult? =
        coreRuntime?.readinessScoreComputeJson(input.toJsonString())
            ?.let { runCatching { ReadinessScoreResult.fromJsonString(it) }.getOrNull() }

    /** Raw JSON form of [computeReadinessScore]. */
    fun computeReadinessScoreJson(inputJson: String): String? =
        coreRuntime?.readinessScoreComputeJson(inputJson)

    /** [computeReadinessScoreJson] tagged with a correlation id. */
    fun computeReadinessScoreJsonTraced(inputJson: String, correlationId: String): String? =
        coreRuntime?.readinessScoreComputeJsonTraced(inputJson, correlationId)

    /**
     * Per-dimension wearable baseline reference — what "normal" currently
     * means for this user. Null before the SRM has enough history.
     */
    fun wearableReference(): WearableReferenceView? =
        coreRuntime?.wearableReferenceJson()
            ?.let { runCatching { WearableReferenceView.fromJsonString(it) }.getOrNull() }


    // ══════════════════════════════════════════════════════════════════ //
    // Cross-device sync                                                   //
    //                                                                     //
    // Every call below throws SyncNativeException when the runtime returns //
    // a failure envelope, so the reason survives instead of collapsing to  //
    // a bare null. Check readiness first with checkSyncReadiness. Calls    //
    // that reach the server suspend and run on Dispatchers.IO, so they are //
    // safe to start from the main thread.                                  //
    // ══════════════════════════════════════════════════════════════════ //

    /** Enable or disable background sync. */
    fun setSyncEnabled(enabled: Boolean) {
        coreRuntime?.setSyncEnabled(enabled)
    }

    /**
     * Trigger an immediate sync cycle and report what moved.
     *
     * @throws IllegalStateException when the native sync runtime is
     *   unavailable — silently reporting "0 pushed, 0 pulled" would read as a
     *   successful no-op sync.
     * @throws SyncNativeException when the runtime reports a failure envelope.
     */
    suspend fun syncNow(): ai.synheart.core.sync.SyncResult {
        val runtime = coreRuntime
            ?: throw IllegalStateException("The native sync runtime is unavailable.")
        return ai.synheart.core.sync.SyncResult.fromRuntimeResponse(onIo { runtime.syncNow() })
    }

    /** Raw sync-cycle response, for hosts that want the full payload. */
    suspend fun syncNowRaw(): JSONObject? = onIo { coreRuntime?.syncNow() }

    /** Create a new sync space owned by this device. */
    suspend fun syncCreateSpace(deviceName: String? = null): JSONObject? =
        onIo { coreRuntime?.syncCreateSpace(deviceName) }

    /** Mint a short-lived pairing token for another device to join with. */
    suspend fun syncGeneratePairing(): JSONObject? = onIo { coreRuntime?.syncGeneratePairing() }

    /**
     * Whether a pairing token from [syncGeneratePairing] was redeemed. Poll it
     * every 2–3 seconds while the code is on screen and stop when the state is
     * terminal or the code has expired; never infer pairing from the device
     * list instead. `EXPIRED` is a normal result, not an error, and `UNKNOWN`
     * means keep waiting.
     *
     * @return null without a runtime, or when the runtime predates the call.
     * @throws SyncNativeException when the runtime reports a failure envelope
     *   (an unknown token, or one for another space, is `PAIRING_INVALID`).
     */
    suspend fun syncPairingStatus(token: String): ai.synheart.core.sync.SyncPairingStatus? =
        onIo { coreRuntime?.syncPairingStatus(token) }
            ?.let { ai.synheart.core.sync.SyncPairingStatus.fromJson(it) }

    /** Join an existing space using a pairing token. */
    suspend fun syncJoinSpace(pairingToken: String, deviceName: String? = null): JSONObject? =
        onIo { coreRuntime?.syncJoinSpace(pairingToken, deviceName) }

    /**
     * Local Device Sync state, no network: whether the engine is built, the
     * space, pending artifacts, the last success, and whether the space key is
     * unlocked. Null without a runtime. For a device count, use
     * [syncListDevices]; the runtime no longer reports one here.
     *
     * @throws SyncNativeException when the runtime reports a failure envelope
     *   (e.g. `STORAGE_UNAVAILABLE` in a build without local storage).
     */
    fun syncStatus(): ai.synheart.core.sync.SyncStatus? =
        coreRuntime?.syncStatus()?.let { ai.synheart.core.sync.SyncStatus.fromJson(it) }

    /** Raw sync-engine status snapshot. */
    fun syncStatusSnapshot(): JSONObject? = coreRuntime?.syncStatus()

    /** Raw sync-readiness snapshot — the native half of [checkSyncReadiness]. */
    fun syncReadinessSnapshot(): JSONObject? = coreRuntime?.syncReadiness()

    /** Recover space access from a recovery key. */
    suspend fun syncRecoverSpace(recoveryKey: String, spaceId: String): JSONObject? =
        onIo { coreRuntime?.syncRecoverSpace(recoveryKey, spaceId) }

    /** Leave the current space; it stays alive for the other devices. */
    suspend fun syncLeaveSpace(): JSONObject? = onIo { coreRuntime?.syncLeaveSpace() }

    /** List devices in the current space. */
    suspend fun syncListDevices(): JSONObject? = onIo { coreRuntime?.syncListDevices() }

    /** Revoke another device's membership. */
    suspend fun syncRevokeDevice(deviceId: String): JSONObject? =
        onIo { coreRuntime?.syncRevokeDevice(deviceId) }

    /** Delete the space for everyone. Owner only. */
    suspend fun syncDeleteSpace(): JSONObject? = onIo { coreRuntime?.syncDeleteSpace() }

    /** Run a blocking sync call off the caller's thread: it waits on the network. */
    private suspend fun <T> onIo(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /**
     * Forget local space state without touching the server. A recovery hatch:
     * it stays available after consent withdrawal, capability change,
     * registration loss, or device revocation.
     */
    fun syncClearLocalSpace(): JSONObject? = coreRuntime?.syncClearLocalSpace()

    // ══════════════════════════════════════════════════════════════════ //
    // Space sharing (core-runtime 0.47.0)                                 //
    //                                                                     //
    // Devices in a sync space can share their HSI: each device seals its  //
    // windows per UTC quarter hour into one end-to-end encrypted, signed  //
    // chunk and fetches the others'. spaceTimeline then returns one       //
    // series per device. Pairing, the roster, keys and the exchange all   //
    // run in the runtime.                                                 //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Whether this build can share HSI across the sync space: the runtime has
     * the space calls (0.47.0+) and the key-agreement callback is registered
     * (Android 12+, where Keystore has key agreement). Sharing still needs
     * sync set up, a registered device and an entitled account;
     * [setSpaceSharing] reports which is missing.
     */
    val spaceSharingSupported: Boolean
        get() = coreRuntime?.let { it.keyAgreementAttached && it.spaceSharingAvailable } ?: false

    /**
     * Turns HSI sharing with the other devices in the sync space on or off.
     *
     * The runtime does not remember it: call it with `true` at every launch,
     * once sync is set up, while the person has sharing on. Off stops sending
     * and receiving; what was received stays. Turning sync off or logging out
     * turns sharing off; logout also removes what the other devices sent.
     * Runs on [Dispatchers.IO].
     *
     * @return the runtime's sharing state, or null without a runtime or when
     *   the runtime predates sharing.
     * @throws ai.synheart.core.config.SyncNativeException with the first unmet
     *   condition: `CONFIGURATION_MISSING` (no sync or no space),
     *   `DEVICE_REGISTRATION_REQUIRED`, a missing key-agreement callback, or an
     *   account the sync service does not entitle.
     */
    suspend fun setSpaceSharing(enabled: Boolean): Boolean? {
        val runtime = coreRuntime ?: return null
        val data = onIo { runtime.spaceSetSharing(enabled) } ?: return null
        return data.opt("sharing") == true
    }

    /**
     * Runs sharing now instead of at its next minute: on foreground, after a
     * sync push, or on wake. Returns at once; the exchange runs in the
     * background. No-op (returns false) when the runtime predates sharing.
     *
     * @throws ai.synheart.core.config.SyncNativeException
     *   (`CONFIGURATION_MISSING` while sharing is off).
     */
    fun spaceSyncNow(): Boolean {
        val runtime = coreRuntime ?: return false
        if (!runtime.spaceSharingAvailable) return false
        runtime.spaceSyncNow()
        return true
    }

    /**
     * HSI over [from]–[to], one series per device in the sync space, bucketed
     * for a chart (minute, half hour or day, the finest that fits
     * [maxPoints]). Reads only the local database, so it is cheap on every
     * redraw. [origins] limits it to those devices and [members] to those
     * members (for example `focus`, `stress`). A bucket with no windows is
     * absent, not zero.
     *
     * @return null when the runtime bridge isn't ready or the runtime predates
     *   the timeline (0.47.0).
     * @throws ai.synheart.core.config.SyncNativeException: `INVALID_ARGUMENT`,
     *   `STORAGE_UNAVAILABLE` (retryable with reason `credential_store_locked`
     *   before the first unlock), or `CRYPTO`.
     */
    fun spaceTimeline(
        from: java.time.Instant,
        to: java.time.Instant,
        origins: List<String>? = null,
        members: List<String>? = null,
        maxPoints: Int? = null,
    ): ai.synheart.core.sync.SpaceTimeline? {
        val runtime = coreRuntime ?: return null
        val query = ai.synheart.core.sync.spaceTimelineQuery(from, to, origins, members, maxPoints)
        return runtime.spaceTimeline(query.toString())
            ?.let { ai.synheart.core.sync.SpaceTimeline.fromJson(it) }
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Space insights (core-runtime 0.49.0)                                //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Whether the loaded runtime has [spaceInsights] and
     * [spaceTimelineBackfill] (core-runtime 0.49.0).
     */
    val spaceInsightsSupported: Boolean
        get() = coreRuntime?.spaceInsightsAvailable ?: false

    /**
     * Ranked facts about [span] across the devices of the sync space, read
     * from the local timeline: what stood out against the person's usual,
     * streaks, changes, devices that differ, links between members,
     * experiments, and for [ai.synheart.core.sync.SpaceInsightsSpan.NOW] each
     * device's latest half-hour against its usual for this time of day. No
     * network and no model.
     *
     * [utcOffsetMin] is the person's offset now (defaults to this device's);
     * days are their local days. [lastDay] ends the period (today when null).
     * [experiments] and [weights] (0 to 2 per member, from the person's
     * feedback) come from the host, which keeps them. [maxFacts] is 1 to 50.
     * Runs on [Dispatchers.IO].
     *
     * @return null when the runtime bridge isn't ready or the runtime predates
     *   insights.
     * @throws IllegalArgumentException for a query the runtime would refuse
     *   (see [ai.synheart.core.sync.spaceInsightsQuery]).
     * @throws ai.synheart.core.config.SyncNativeException for
     *   `INVALID_ARGUMENT` or `STORAGE_UNAVAILABLE`.
     */
    suspend fun spaceInsights(
        span: ai.synheart.core.sync.SpaceInsightsSpan,
        utcOffsetMin: Int? = null,
        lastDay: java.time.LocalDate? = null,
        experiments: List<ai.synheart.core.sync.SpaceInsightExperiment> = emptyList(),
        weights: Map<String, Double> = emptyMap(),
        maxFacts: Int? = null,
    ): ai.synheart.core.sync.SpaceInsights? {
        val query = ai.synheart.core.sync.spaceInsightsQuery(
            span = span,
            utcOffsetMin = utcOffsetMin
                ?: (java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000),
            lastDay = lastDay,
            experiments = experiments,
            weights = weights,
            maxFacts = maxFacts,
        )
        val runtime = coreRuntime ?: return null
        return onIo { runtime.spaceInsights(query.toString()) }
            ?.let { ai.synheart.core.sync.SpaceInsights.fromJson(it) }
    }

    /**
     * Folds HSI documents the host kept into this device's timeline, so
     * [spaceInsights] can compare with a usual from the first day instead of
     * waiting for new windows. Send this device's own documents only, as the
     * runtime emitted them, oldest first, at most 1000 per call. Set [replace]
     * on the first batch when the host's history holds every window the
     * runtime emitted; windows already held are skipped, so a repeat is safe.
     * Runs on [Dispatchers.IO].
     *
     * @return null when the runtime bridge isn't ready or the runtime predates
     *   the call.
     * @throws IllegalArgumentException for more than 1000 documents.
     * @throws ai.synheart.core.config.SyncNativeException on a runtime failure.
     */
    suspend fun spaceTimelineBackfill(
        docs: List<JSONObject>,
        replace: Boolean = false,
    ): ai.synheart.core.sync.SpaceTimelineBackfillResult? {
        val request = ai.synheart.core.sync.spaceTimelineBackfillRequest(docs, replace)
        val runtime = coreRuntime ?: return null
        return onIo { runtime.spaceTimelineBackfill(request.toString()) }
            ?.let { ai.synheart.core.sync.SpaceTimelineBackfillResult.fromJson(it) }
    }


    /**
     * Whether [operation] can run right now, and if not, precisely why.
     *
     * Composes SDK-side authorization (activation, cloud consent, capability)
     * with the native readiness snapshot, so a host can render a specific
     * blocker rather than a generic "sync unavailable".
     */
    fun checkSyncReadiness(operation: ai.synheart.core.sync.SyncOperation):
        ai.synheart.core.sync.SyncReadiness {
        val snapshot = runCatching { syncReadinessSnapshot() }.getOrNull()
        return ai.synheart.core.sync.SyncReadiness.evaluate(
            operation = operation,
            // SYNSYNC is the sync feature; CLOUD still counts for hosts that
            // activated only that before SYNSYNC existed.
            activated = isActivated(SynheartFeature.SYNSYNC) || isActivated(SynheartFeature.CLOUD),
            cloudConsentGranted = consentEffectiveStateTyped()?.cloudUpload ?: false,
            capabilityAllowed = isCapabilityAllowed(SynheartFeature.SYNSYNC),
            nativeSnapshot = snapshot,
        )
    }

    /**
     * Whether background sync is enabled, preferring the runtime's own view
     * and falling back to the configured value before the runtime loads.
     */
    fun getSyncStatus(): ai.synheart.core.sync.SyncStatus {
        val snapshot = runCatching { syncStatusSnapshot() }.getOrNull()
        val status = snapshot?.let { ai.synheart.core.sync.SyncStatus.fromJson(it) }
            ?: ai.synheart.core.sync.SyncStatus(enabled = false)
        return if (snapshot?.has("enabled") == true) {
            status
        } else {
            status.copy(enabled = synheartConfig?.sync?.enabled ?: false)
        }
    }

    /**
     * Export an encrypted, passphrase-protected baseline blob (base64) for
     * offline transfer to another device.
     */
    fun baselineExportOffline(passphrase: String): String? =
        coreRuntime?.baselineExportOffline(passphrase)

    /** Import a blob produced by [baselineExportOffline]. Returns the report JSON. */
    fun baselineImportOffline(passphrase: String, blobB64: String): JSONObject? =
        coreRuntime?.baselineImportOffline(passphrase, blobB64)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    // ══════════════════════════════════════════════════════════════════ //
    // Cloud upload queue and HSI history                                  //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Depth of the outbound upload queue.
     *
     * Diagnostic only — do not surface it to end users. It fluctuates on every
     * flush tick and reads as scary noise; drive user-facing copy from
     * [cloudSyncStatus] or [lastIngestSuccessAtMs] instead.
     */
    val uploadQueueLength: Int get() = coreRuntime?.uploadQueueLength() ?: 0

    /**
     * Wall-clock time of the most recent successful ingest, or null when
     * nothing has uploaded yet. This is what a "Synced N min ago" badge reads.
     */
    val lastIngestSuccessAtMs: Long? get() = coreRuntime?.lastIngestSuccessAtMs()

    @Volatile
    private var lastUploadBatchIdValue: String? = null

    @Volatile
    private var lastUploadAtValue: java.time.Instant? = null

    @Volatile
    private var lastUploadErrorValue: String? = null

    @Volatile
    private var lastUploadAttemptAtValue: java.time.Instant? = null

    /** Batch id from the last successful cloud ingest, or null. */
    val lastUploadBatchId: String? get() = lastUploadBatchIdValue

    /** Time of the last successful cloud ingest, or null. */
    val lastUploadAt: java.time.Instant? get() = lastUploadAtValue

    /** Last upload error, or null when the last attempt succeeded. */
    val lastUploadError: String? get() = lastUploadErrorValue

    /** Time of the last upload attempt, success or failure. */
    val lastUploadAttemptAt: java.time.Instant? get() = lastUploadAttemptAtValue

    /** Record an upload attempt. Internal bookkeeping for [SynheartIngestion]. */
    internal fun recordUploadAttempt(error: String?) {
        lastUploadAttemptAtValue = java.time.Instant.now()
        lastUploadErrorValue = error
    }

    /** Record a successful flush. Internal bookkeeping for [SynheartIngestion]. */
    internal fun recordUploadSuccess(batchId: String?, uploaded: Int) {
        val now = java.time.Instant.now()
        lastUploadAtValue = now
        lastUploadErrorValue = null
        if (uploaded > 0) {
            lastUploadBatchIdValue = batchId ?: "flush_${now.toEpochMilli()}"
        }
    }

    /**
     * Aggregate cloud-sync state for host UI — one pill, not three signals to
     * combine by hand. See [CloudSyncStatus].
     */
    val cloudSyncStatus: ai.synheart.core.modules.cloud.CloudSyncStatus
        get() {
            val cloudOn = consentEffectiveStateTyped()?.cloudUpload ?: false
            if (!cloudOn) return ai.synheart.core.modules.cloud.CloudSyncStatus.LOCAL_ONLY
            if (uploadQueueLength > 0) {
                return ai.synheart.core.modules.cloud.CloudSyncStatus.SYNCING
            }
            if (lastIngestSuccessAtMs != null) {
                return ai.synheart.core.modules.cloud.CloudSyncStatus.SYNCED
            }
            return ai.synheart.core.modules.cloud.CloudSyncStatus.PENDING
        }

    /** Bridge-first ingestion facade for queue + upload orchestration. */
    val ingestion: ai.synheart.core.modules.cloud.SynheartIngestion
        get() = ai.synheart.core.modules.cloud.SynheartIngestion

    // ── HSI history (on-device mirror of uploaded payloads) ──────────────
    //
    // The native ingest connector deletes rows from the outbound upload queue
    // on HTTP 200 — that table is pure "pending uploads". `hsi_history` is a
    // separate on-device table keeping a copy of each successfully uploaded
    // HSI payload, so apps can render offline timelines and users keep access
    // to their data. Retention is age-based (default 30 days, enforced
    // natively on each archive pass). These are pure on-device operations —
    // no network I/O.

    /**
     * Archived HSI payloads, oldest first. [sinceMs] of 0 returns all;
     * [limit] of 0 is unbounded. Empty when no cloud connector is wired.
     */
    fun listHsiHistory(sinceMs: Long = 0, limit: Long = 0): List<JSONObject> {
        val arr = coreRuntime?.hsiHistoryList(sinceMs, limit) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /**
     * Fetch normalized HSI windows from the **cloud archive** for
     * `[fromMs, toMs]`.
     *
     * Unlike [listHsiHistory] (the on-device 30-day mirror) this pulls the
     * user's archived windows from the cloud — the source of truth for
     * historical (>30-day) and cross-device HSI. Consent- and
     * device-auth-gated runtime-side; empty when cloud is not
     * configured/consented, the range is empty, or the vendored runtime
     * predates this capability.
     *
     * Since runtime 0.42.1 a read that times out is an error, not an empty
     * archive: after an empty result check [runtimeBridge]'s `lastError`
     * before telling the person they have no history.
     *
     * The underlying FFI call performs the network round-trip synchronously
     * (native `block_on`), so drive it from a background dispatcher.
     */
    fun fetchCloudHsiWindows(fromMs: Long, toMs: Long): List<JSONObject> {
        val arr = coreRuntime?.fetchCloudHsi(fromMs, toMs) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /** Number of archived HSI payloads currently on-device. */
    fun hsiHistoryCount(): Long = coreRuntime?.hsiHistoryCount() ?: 0L

    /**
     * Wipe the on-device HSI history, for user-initiated "delete my data"
     * flows. Does NOT clear the outbound upload queue — anything already
     * pending will still be sent.
     */
    fun clearHsiHistory(): Boolean = coreRuntime?.hsiHistoryClear() ?: false

    /**
     * Whether a full batch ingest runs when a session stops. Null leaves the
     * decision to the runtime's own configuration.
     */
    @Volatile
    var batchIngestOnStop: Boolean? = null
        private set

    /** Set the [batchIngestOnStop] policy for subsequent sessions. */
    fun setBatchIngestOnStop(enabled: Boolean?) {
        batchIngestOnStop = enabled
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Consent                                                            //
    // ══════════════════════════════════════════════════════════════════ //

    /** Configure the runtime's cloud consent client. Returns true on success. */
    fun consentConfigureCloud(baseUrl: String, appId: String? = null): Boolean =
        coreRuntime?.consentConfigureCloud(baseUrl, appId ?: synheartConfig?.appId.orEmpty())
            ?: false

    /** The editable consent form as raw JSON. */
    fun consentGetEditableForm(): JSONObject? =
        coreRuntime?.consentGetEditableForm()
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** The editable consent form, typed. Prefer this over the raw JSON form. */
    fun consentGetEditableFormTyped(): ai.synheart.core.modules.consent.ConsentForm? =
        consentGetEditableForm()?.let {
            runCatching { ai.synheart.core.modules.consent.ConsentForm.fromJson(it) }.getOrNull()
        }

    /**
     * Submit a consent form: mints or refreshes the cloud consent token under
     * the runtime's current subject. Returns the service result, including the
     * issued token or an `error`.
     */
    suspend fun consentSubmitForm(
        formJson: String,
        deviceId: String? = null,
        platform: String = "android",
        userId: String? = null,
    ): JSONObject? {
        val cr = coreRuntime ?: return null
        val raw = cr.consentSubmitForm(deviceId, platform, userId, formJson) ?: return null
        val result = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        // Keep the SDK's consent mirror in step with what the runtime just
        // minted, so a host reading `currentConsent` right after submitting
        // does not see the pre-submit snapshot.
        runCatching { syncConsentModuleFromRuntime() }
        return result
    }

    /** Typed form of [consentSubmitForm]. */
    suspend fun consentSubmitFormTyped(
        form: ai.synheart.core.modules.consent.ConsentForm,
        deviceId: String? = null,
        platform: String = "android",
        userId: String? = null,
    ): JSONObject? = consentSubmitForm(form.toJson().toString(), deviceId, platform, userId)

    /** Cloud consent status (e.g. `{"status":"granted"}`). */
    fun consentStatus(): JSONObject? =
        coreRuntime?.consentStatus()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * Effective consent state as raw JSON — what the user actually chose,
     * token-authoritative when a token is present.
     */
    fun consentEffectiveState(): JSONObject? =
        coreRuntime?.consentEffectiveState()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * Effective consent state, typed.
     *
     * This is the right call for rendering consent UI. [hasConsent] answers a
     * different question — whether a channel is *enforceable* right now, which
     * a cloud-configured app reads as false until the consent service issues a
     * token, whatever the user chose.
     */
    fun consentEffectiveStateTyped(): ai.synheart.core.modules.consent.ConsentEffectiveState? =
        consentEffectiveState()?.let {
            runCatching {
                ai.synheart.core.modules.consent.ConsentEffectiveState.fromJson(it)
            }.getOrNull()
        }

    /** Stream of consent snapshots, emitting on every change. */
    val consentChanges: Flow<ConsentSnapshot>
        get() = consentModule?.observe() ?: kotlinx.coroutines.flow.emptyFlow()

    /** True when the consent token is close enough to expiry to re-mint. */
    fun consentNeedsTokenRefresh(): Boolean = coreRuntime?.consentNeedsTokenRefresh() ?: false

    /** Clear the stored consent token and snapshot. */
    fun consentClearStored(): Boolean = coreRuntime?.consentClearStored() ?: false

    /** Revoke one consent channel by its wire key (e.g. `"cloudUpload"`). */
    suspend fun revokeConsentType(consentType: String) = revokeConsent(consentType)

    /**
     * Record that the user explicitly declined, as distinct from never having
     * been asked — so a host does not re-prompt someone who already said no.
     */
    suspend fun denyConsent() {
        consentModule?.denyConsent()
    }

    /** True when no consent decision has been recorded yet. */
    fun needsConsent(): Boolean {
        val current = consentModule?.current() ?: return true
        return !current.explicitlyDenied &&
            !current.biosignals &&
            !current.behavior &&
            !current.phoneContext &&
            !current.cloudUpload &&
            !current.vendorSync &&
            !current.research &&
            !current.syni
    }

    /** The SDK's current consent snapshot as a channel-keyed map. */
    fun getConsentStatusMap(): Map<String, Boolean> {
        val current = consentModule?.current() ?: return emptyMap()
        return ai.synheart.core.modules.interfaces.ConsentType.entries.associate {
            it.wireKey to current.allows(it)
        }
    }

    /** Cloud consent status string (`granted` / `pending` / …), or null. */
    fun getConsentStatus(): String? = consentStatus()?.optString("status")?.takeIf {
        it.isNotEmpty()
    }

    /** Mint-time metadata about the stored consent token, or null when none is stored. */
    fun getConsentInfo(): JSONObject? = consentStatus()

    /** The stored cloud consent token, or null. */
    fun getCurrentConsentToken(): String? =
        consentStatus()?.optString("token")?.takeIf { it.isNotEmpty() }

    /**
     * Sync the SDK's consent mirror from the runtime's effective state, so the
     * two cannot disagree after a token mint.
     */
    private suspend fun syncConsentModuleFromRuntime() {
        val effective = consentEffectiveStateTyped() ?: return
        val current = consentModule?.current() ?: ConsentSnapshot.none()
        consentModule?.updateConsent(
            current.copyWith(
                biosignals = effective.biosignals,
                phoneContext = effective.phoneContext,
                behavior = effective.behavior,
                cloudUpload = effective.cloudUpload,
                syni = effective.syni,
                vendorSync = effective.vendorSync,
                research = effective.research,
            ),
        )
    }

    /** Record a signed study-consent affirmation payload. */
    fun recordStudyConsent(payloadJson: String): JSONObject? =
        coreRuntime?.recordStudyConsent(payloadJson)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Current research-study enrolment status. */
    fun researchStudyStatus(): JSONObject? =
        coreRuntime?.researchStudyStatus()?.let { runCatching { JSONObject(it) }.getOrNull() }

    // ══════════════════════════════════════════════════════════════════ //
    // Data deletion (GDPR Article 17)                                     //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * File an erasure request for this subject's cloud-held data.
     *
     * [dryRun] returns an inventory of what would be deleted without deleting
     * anything — worth showing the user before the irreversible call.
     */
    fun requestDataDeletion(
        reason: String? = null,
        contact: String? = null,
        dryRun: Boolean = false,
    ): DataDeletionRequest? =
        coreRuntime?.requestDataDeletion(reason, contact, dryRun)
            ?.let { runCatching { DataDeletionRequest.fromJson(JSONObject(it)) }.getOrNull() }

    /** Status of one erasure request, by its `request_id`. */
    fun dataDeletionStatus(requestId: String): DataDeletionRequest? =
        coreRuntime?.getDataDeletion(requestId)
            ?.let { runCatching { DataDeletionRequest.fromJson(JSONObject(it)) }.getOrNull() }

    /** Page through this subject's erasure requests. */
    fun listDataDeletions(limit: Int = 20, offset: Int = 0): DataDeletionList =
        coreRuntime?.listDataDeletions(limit, offset)
            ?.let { runCatching { DataDeletionList.fromJson(JSONObject(it)) }.getOrNull() }
            ?: DataDeletionList(emptyList(), 0)

    /** Erase everything held on this device. Local only — the cloud is untouched. */
    suspend fun deleteLocalData(): Boolean = coreRuntime?.wipeLocalData() ?: false

    /**
     * Request cloud-side erasure. A convenience wrapper over
     * [requestDataDeletion] for hosts that just want the request filed.
     */
    fun deleteCloudData(reason: String? = null, contact: String? = null): DataDeletionRequest? =
        requestDataDeletion(reason = reason, contact = contact, dryRun = false)

    /**
     * Clear one module's cached data without touching the rest. Returns false
     * for an unknown module name.
     */
    suspend fun deleteModuleData(module: String): Boolean = when (module.lowercase()) {
        "wear" -> { wearModule?.clearCache(); true }
        "behavior" -> { behaviorModule?.clearCache(); true }
        "phone" -> { phoneModule?.clearCache(); true }
        else -> false
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Device auth                                                        //
    // ══════════════════════════════════════════════════════════════════ //

    /** Device-auth status as reported by the runtime. */
    fun coreDeviceAuthStatus(): JSONObject? =
        coreRuntime?.deviceAuthStatus()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * Build a device-signed proof header for an outbound request the host
     * makes itself. Null when no device key is registered.
     */
    fun buildProofHeader(method: String, absoluteUrl: String): String? =
        coreRuntime?.buildProofHeader(method, absoluteUrl)

    /** True when the loaded runtime exposes the SDK device-auth entry points. */
    val coreSdkDeviceAuthAvailable: Boolean
        get() = coreRuntime?.let { it.isOpen && "sdk_build_proof_header" !in it.missingSymbols }
            ?: false

    /** True once a registration has completed through the runtime in this process. */
    @Volatile
    var deviceAuthUsedCoreRuntime: Boolean = false
        private set

    /**
     * Make sure this device is registered for the current subject, registering
     * it if not. Returns true when the device ends up registered.
     *
     * Safe to call repeatedly — an already-registered device short-circuits.
     */
    suspend fun ensureDeviceAuthRegistered(): Boolean = try {
        ensureDeviceAuthRegisteredOrThrow()
    } catch (e: SynheartNativeException) {
        SynheartLogger.log("[Synheart] ensureDeviceAuthRegistered failed: $e")
        false
    }

    /**
     * [ensureDeviceAuthRegistered], but a refusal throws
     * [SynheartNativeException] instead of returning false, so a host can tell
     * "not configured" (false) from "the server said no" (the exception's
     * `code`, e.g. `REGISTRATION_REJECTED` or `DEVICE_ACCOUNT_MISMATCH`).
     */
    suspend fun ensureDeviceAuthRegisteredOrThrow(): Boolean {
        val cr = coreRuntime ?: return false
        val status = runCatching { coreDeviceAuthStatus() }.getOrNull()
        if (isRegisteredStatus(status)) {
            deviceAuthUsedCoreRuntime = true
            return true
        }
        val clientId = subjectId ?: return false
        val outcome = registerDevice(cr, clientId)
        if (outcome.ok) {
            deviceAuthUsedCoreRuntime = true
            return true
        }
        outcome.nativeError?.let { throw SynheartNativeException(it) }
        return false
    }

    /**
     * Refresh this device's server attestation without changing its identity:
     * same `device_id`, hardware key and sync membership.
     *
     * The verb for a stale attestation. Registration is first-run only — the
     * runtime refuses it while a usable identity exists.
     *
     * Returns false when there is no runtime or it predates the call. Throws
     * [SynheartNativeException] when the server refuses; the device then keeps
     * the verdict it had, so a failure is safe to retry later. The code
     * `DEVICE_REGISTRATION_REQUIRED` means the server has no record of this
     * device at all.
     */
    suspend fun reattestDeviceAuth(): Boolean {
        val cr = coreRuntime ?: return false
        if (!cr.reattestDeviceAvailable) return false
        val data = onIo { cr.reattestDevice() } ?: return false
        if (data.optString("device_id").isEmpty()) return false
        deviceAuthUsedCoreRuntime = true
        return true
    }

    /** A device-auth status reports a usable registration. */
    private fun isRegisteredStatus(status: JSONObject?): Boolean =
        status != null &&
            (status.optString("status") == "registered" || status.optBoolean("registered", false))

    private data class RegisterOutcome(
        val ok: Boolean,
        val error: String? = null,
        val nativeError: SynheartNativeError? = null,
    )

    /**
     * Set when registration last failed with `STORAGE_UNAVAILABLE`, so the
     * next attempt first tries to restore the stored identity.
     */
    @Volatile
    private var identityStoreWasUnavailable = false

    /**
     * `sdk_register_device`, handling `STORAGE_UNAVAILABLE` (runtime 0.42.1+).
     *
     * That code means the Keystore did not answer, so the runtime cannot tell
     * whether an identity is already stored. Registering anyway would mint a
     * second device for the same install. The remedy is to wait, install the
     * crypto callbacks again (which restores a stored identity), and register
     * only if the device is still unregistered — twice, after 1 s and 3 s.
     * When the store stays unavailable the failure is returned, and the next
     * call starts with the restore.
     */
    private suspend fun registerDevice(cr: CoreRuntimeBridge, clientId: String): RegisterOutcome {
        if (identityStoreWasUnavailable) {
            identityStoreWasUnavailable = false
            if (cr.setSdkCryptoCallbacks() == 0 && restoredRegistration(cr)) return RegisterOutcome(true)
        }
        val waitsMs = longArrayOf(1_000, 3_000)
        var attempt = 0
        while (true) {
            // Blocks on the attestation callback (up to ~30 s on a cold Play
            // Integrity bind), so never on the caller's thread.
            val raw = onIo { runCatching { cr.registerDevice(clientId) }.getOrNull() }
            val reg = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            // The runtime returns the `{ok, data|error}` envelope; a bare
            // payload is tolerated for an older runtime.
            val data = reg?.optJSONObject("data") ?: reg
            if (reg != null && reg.optBoolean("ok", true) && !reg.has("error") &&
                data?.optString("device_id").orEmpty().isNotEmpty()
            ) {
                return RegisterOutcome(true)
            }
            val nativeError = (reg?.opt("error") as? JSONObject)
                ?.let { runCatching { SynheartNativeError.fromJson(it) }.getOrNull() }
                ?: cr.lastError
            val code = registrationErrorCode(reg) ?: nativeError?.code
            if (code != "STORAGE_UNAVAILABLE") {
                return RegisterOutcome(false, code ?: reg?.opt("error")?.toString(), nativeError)
            }
            if (attempt >= waitsMs.size) {
                identityStoreWasUnavailable = true
                return RegisterOutcome(false, code, nativeError)
            }
            SynheartLogger.log(
                "[Synheart] Credential store unavailable during registration; " +
                    "retrying after ${waitsMs[attempt] / 1000}s.",
            )
            kotlinx.coroutines.delay(waitsMs[attempt])
            attempt++
            if (cr.setSdkCryptoCallbacks() == 0 && restoredRegistration(cr)) return RegisterOutcome(true)
        }
    }

    /** The `error.code` of a registration envelope, if it carries one. */
    private fun registrationErrorCode(reg: JSONObject?): String? {
        val error = reg?.opt("error") ?: return null
        return when (error) {
            is JSONObject -> error.optString("code").takeIf { it.isNotEmpty() }
            else -> error.toString().takeIf { it.isNotEmpty() }
        }
    }

    /** Whether reinstalling the crypto callbacks restored a registration for this subject. */
    private fun restoredRegistration(cr: CoreRuntimeBridge): Boolean {
        val status = cr.deviceAuthStatus()?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return false
        val registered = status.optString("status") == "registered" || status.optBoolean("registered", false)
        if (!registered) return false
        val stored = status.optString("subject_id").takeIf { it.isNotEmpty() } ?: return true
        return subjectId == null || stored == subjectId
    }

    /**
     * Formerly a forced fresh registration. The runtime now refuses to register
     * a device that already has an identity, so this re-attests instead.
     */
    @Deprecated(
        "Use reattestDeviceAuth; registration is first-run only.",
        ReplaceWith("reattestDeviceAuth()"),
    )
    suspend fun reregisterDeviceAuth(): Boolean = reattestDeviceAuth()

    // ══════════════════════════════════════════════════════════════════ //
    // Vendor event store                                                  //
    // ══════════════════════════════════════════════════════════════════ //

    /** Most recent stored event for `(provider, eventType)`, or null. */
    fun getLatestVendorEvent(provider: String, eventType: String): JSONObject? =
        coreRuntime?.getLatestVendorEvent(provider, eventType)

    /** Query the stored vendor events. */
    fun queryVendorEvents(queryJson: String): List<JSONObject> {
        val arr = coreRuntime?.queryVendorEvents(queryJson) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /**
     * Drop every stored event for a provider — the unlink path. Returns the
     * number of rows deleted.
     */
    fun deleteVendorEventsForProvider(provider: String): Long =
        coreRuntime?.deleteVendorEventsForProvider(provider) ?: 0L

    /** Persist a canonical vendor event. Returns true on success. */
    fun ingestVendorEvent(eventJson: String): Boolean =
        coreRuntime?.ingestVendorEvent(eventJson) ?: false

    // ══════════════════════════════════════════════════════════════════ //
    // Lab protocol                                                        //
    // ══════════════════════════════════════════════════════════════════ //

    /** True when the lab module is compiled into the loaded runtime. */
    val isLabAvailable: Boolean get() = coreRuntime?.isLabAvailable() ?: false

    /** True when this runtime exposes the lab metadata entry points. */
    val isLabMetadataAvailable: Boolean
        get() = coreRuntime?.let { "lab_ensure_metadata" !in it.missingSymbols } ?: false

    /** True when this runtime can re-enqueue a finalized lab session. */
    val isLabReenqueueAvailable: Boolean
        get() = coreRuntime?.let { "reenqueue_lab_session" !in it.missingSymbols } ?: false

    /** Start a lab protocol. */
    fun labStart(protocolJson: String, startedAtMs: Long = System.currentTimeMillis()): Boolean =
        coreRuntime?.labStart(protocolJson, startedAtMs) ?: false

    /** Open a lab window; returns its id. */
    fun labOpenWindow(
        windowType: String,
        parentId: String? = null,
        label: String? = null,
        startedAtMs: Long = System.currentTimeMillis(),
    ): String? = coreRuntime?.labOpenWindow(parentId, windowType, label, startedAtMs)

    /** Close a lab window. */
    fun labCloseWindow(windowId: String, endedAtMs: Long = System.currentTimeMillis()): Boolean =
        coreRuntime?.labCloseWindow(windowId, endedAtMs) ?: false

    /** Set values on a lab window. */
    fun labSetWindowValues(windowId: String, valuesJson: String): Boolean =
        coreRuntime?.labSetWindowValues(windowId, valuesJson) ?: false

    /** Merge a patch into the protocol's extra data. */
    fun labMergeSessionExtraData(patchJson: String): Boolean =
        coreRuntime?.labMergeExtraData(patchJson) ?: false

    /** Set state overrides on a lab window. */
    fun labSetWindowStateOverrides(windowId: String, overridesJson: String): Boolean =
        coreRuntime?.labSetStateOverrides(windowId, overridesJson) ?: false

    /** Finalize the protocol and return the session JSON. */
    fun labFinalize(endedAtMs: Long = System.currentTimeMillis()): String? =
        coreRuntime?.labFinalize(endedAtMs)

    /** Export the in-progress protocol as JSON. */
    fun labExportJson(): String? = coreRuntime?.labExportJson()

    /** Ensure a lab metadata record exists for this device/user. */
    fun labEnsureMetadata(
        deviceId: String,
        platform: String = "android",
        osVersion: String = android.os.Build.VERSION.RELEASE ?: "",
        userInfoJson: String? = null,
        deviceExtraJson: String? = null,
    ): String? = coreRuntime?.labEnsureMetadata(
        deviceId,
        platform,
        osVersion,
        userInfoJson,
        deviceExtraJson,
    )

    /** Id of the current lab metadata record, or null. */
    fun labCurrentMetadataId(): String? = coreRuntime?.labCurrentMetadataId()

    /** Mark the metadata record dirty so it re-uploads. */
    fun labMarkMetadataDirty(reason: String): Boolean =
        coreRuntime?.labMarkMetadataDirty(reason) ?: false

    /** Re-enqueue a finalized lab session for upload. Returns true on success. */
    fun labReenqueueSession(sessionJson: String): Boolean =
        coreRuntime?.reenqueueLabSession(sessionJson) == 0

    // ══════════════════════════════════════════════════════════════════ //
    // Typed baseline snapshots                                            //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Host-facing facade for typed baseline-snapshot access — one cached
     * envelope per [ai.synheart.core.baseline.BaselineKind].
     */
    val baselineSnapshots: ai.synheart.core.baseline.BaselineSnapshots =
        ai.synheart.core.baseline.BaselineSnapshots()

    // ══════════════════════════════════════════════════════════════════ //
    // Feature modules                                                     //
    // ══════════════════════════════════════════════════════════════════ //

    /** The breathing-compliance module, or null before [initialize]. */
    val breathing: ai.synheart.core.modules.breathing.BreathingModule?
        get() = breathingModule

    private var breathingModule: ai.synheart.core.modules.breathing.BreathingModule? = null

    /**
     * The wear module, for hosts wiring their own sources or reading module
     * status. Null before [initialize].
     */
    @get:JvmName("wearModule")
    val wearModulePublic: WearModule? get() = wearModule

    // ══════════════════════════════════════════════════════════════════ //
    // Watch session API                                                   //
    //                                                                     //
    // Runs a session on a paired Wear OS watch. The watch owns the session //
    // and computes the metrics; the phone only relays commands and events. //
    // ══════════════════════════════════════════════════════════════════ //

    private var watchSessionModule: WatchSessionModule? = null

    /** Whether a watch session is currently running. */
    val isWatchSessionActive: Boolean get() = watchSessionModule?.isActive ?: false

    /** The active watch session's id, if any. */
    val activeWatchSessionId: String? get() = watchSessionModule?.activeSessionId

    /**
     * Events from the active watch session.
     *
     * `SessionStarted` → `SessionFrame*` → `SessionSummary`; each frame carries
     * the HR metrics the watch computed. Empty before [initialize] rather than
     * throwing, so a host can subscribe during composition.
     */
    val watchSessionEvents: Flow<ai.synheart.session.SessionEvent>
        get() = watchSessionModule?.events ?: kotlinx.coroutines.flow.emptyFlow()

    /**
     * Watch connectivity, or null before [initialize].
     *
     * Null means this SDK was never initialized; a returned
     * `WatchStatus(supported = false)` means the device has no watch transport
     * at all. Worth telling apart — the first is a wiring mistake, the second is
     * the hardware.
     */
    suspend fun getWatchStatus(): ai.synheart.session.WatchStatus? =
        watchSessionModule?.getWatchStatus()

    /**
     * Start a session on the companion watch.
     *
     * @throws IllegalStateException before [initialize], or when a watch session
     *   is already running.
     */
    fun startWatchSession(
        config: ai.synheart.session.SessionConfig,
    ): Flow<ai.synheart.session.SessionEvent> {
        val mod = checkNotNull(watchSessionModule) {
            "Synheart must be initialized before starting a watch session"
        }
        return mod.startSession(config)
    }

    /**
     * Watch heart-rate samples forwarded into the engine.
     *
     * Worth surfacing separately from the session's event count: events prove
     * the companion is talking, this proves the engine is being fed. The two
     * fail independently — a companion can relay session events while its
     * sensor reads nothing.
     */
    val watchHrSampleCount: Int get() = watchSessionModule?.hrSampleCount ?: 0

    /** Stop the active watch session. No-op when none is running. */
    suspend fun stopWatchSession() {
        watchSessionModule?.stopSession()
    }

    /**
     * The real biosignal source, when one is attached.
     *
     * Present only when the config declared `wearConfig`; null otherwise, and
     * null when the host is driving biosignals itself through [pushWearHr] /
     * [pushRr].
     */
    private val wearSourceHandler: SynheartWearSourceHandler?
        get() = wearModule?.attachedSources
            ?.filterIsInstance<SynheartWearSourceHandler>()
            ?.firstOrNull()

    /**
     * Whether a real biosignal source is attached.
     *
     * False when the config declared no `wearConfig`, or when the source failed
     * to construct. Distinct from "no samples yet": an attached source that is
     * emitting nothing is a permission or availability problem, not a wiring
     * one, and the two have completely different fixes.
     */
    val hasWearSource: Boolean get() = wearSourceHandler != null

    /**
     * Whether the platform health store can be queried at all.
     *
     * False when Health Connect is not installed — the permission map comes back
     * empty rather than all-false, so an absent store is otherwise
     * indistinguishable from a store that simply denied everything.
     */
    val isWearPlatformAvailable: Boolean get() = wearPermissionStatus().isNotEmpty()

    /**
     * Ask `synheart-wear` to request the health permissions.
     *
     * **This cannot show a prompt on Health Connect today.** Health Connect
     * grants are driven by an `ActivityResultContract`, and synheart-wear keeps
     * its contract `internal` — so the call resolves without any UI appearing
     * and returns the grants as they already stood. A host that treats the
     * returned map as "the user answered" will conclude they declined.
     *
     * Use [openHealthPermissionSettings] instead until synheart-wear publishes
     * its contract, or register Health Connect's own
     * `PermissionController.createRequestPermissionResultContract()` in your
     * Activity.
     *
     * Returns the grant map, empty when no wear source is attached.
     */
    suspend fun requestWearPermissions(): Map<String, Boolean> =
        wearSourceHandler?.requestPermissions()?.mapKeys { it.key.name } ?: emptyMap()

    /**
     * Open Health Connect's permission screen for this app.
     *
     * The working grant path on Android today, and the reason it exists here:
     * manifest declarations are not grants, Health Connect gates reads behind a
     * user decision, and [requestWearPermissions] cannot raise that decision
     * itself. Without a grant the wear source polls an empty store forever and
     * every sample arrives carrying nothing — indistinguishable from a
     * paired-but-silent wearable.
     *
     * Returns false when Health Connect is not present to open, so a caller can
     * say so rather than appearing to do nothing.
     */
    fun openHealthPermissionSettings(context: Context): Boolean {
        val intent = android.content.Intent(ACTION_MANAGE_HEALTH_PERMISSIONS)
            .putExtra(android.content.Intent.EXTRA_PACKAGE_NAME, context.packageName)
            // Callable from a non-Activity context (a ViewModel, say).
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }
            .onFailure {
                SynheartLogger.log(
                    "[Synheart] could not open Health Connect permissions: ${it.message}",
                )
            }
            .isSuccess
    }

    /**
     * Health Connect's per-app permission screen.
     *
     * Declared here rather than taken from `androidx.health.connect` so this
     * does not add a dependency for one string constant.
     */
    private const val ACTION_MANAGE_HEALTH_PERMISSIONS =
        "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS"

    /**
     * Current health-permission grants, without prompting.
     *
     * Keyed by permission NAME rather than `synheart-wear`'s `PermissionType`:
     * that library is an `implementation` dependency, so its types are not on a
     * consumer's compile classpath and returning one would make this method
     * uncallable from a host that does not itself depend on synheart-wear.
     */
    fun wearPermissionStatus(): Map<String, Boolean> =
        wearSourceHandler?.permissionStatus()?.mapKeys { it.key.name } ?: emptyMap()

    /** True when heart rate and HRV are both readable. */
    val hasWearPermissions: Boolean
        get() = wearPermissionStatus().let { st ->
            st.isNotEmpty() && st.values.all { it }
        }

    /**
     * Live stream of raw wear samples. Empty before [initialize] rather than
     * throwing, so a host can subscribe during composition and have it start
     * producing once the module is up.
     */
    val wearSampleStream: Flow<WearSample>
        get() = wearModule?.sampleFlow ?: kotlinx.coroutines.flow.emptyFlow()


    /**
     * Clear the in-memory session history and the delivery deduper.
     *
     * Both are per-session: a retained window id would suppress the next
     * session's first window, and retained windows would leak across the
     * session boundary in [getSessionHsiWindows].
     */
    private fun resetSessionBuffers() {
        synchronized(sessionHsiWindows) { sessionHsiWindows.clear() }
        hsiDeduper.reset()
    }

    /**
     * Flush the upload queue on session stop when the host asked for it.
     *
     * Opt-in via [setBatchIngestOnStop]: null leaves the decision to the
     * runtime's own upload cadence, which is the default.
     */
    private suspend fun maybeFlushOnStop() {
        if (batchIngestOnStop != true) return
        try {
            ingestion.flushIfEligible()
        } catch (e: Exception) {
            SynheartLogger.log("[Synheart] batch ingest on stop failed: ${e.message}")
        }
    }


    // ══════════════════════════════════════════════════════════════════ //
    // Per-module collection control                                       //
    //                                                                     //
    // These start and stop one collector without tearing down the module, //
    // so a host can run behavior-only, wear-only, or any combination      //
    // without a full session restart.                                     //
    // ══════════════════════════════════════════════════════════════════ //

    @Volatile
    private var wearCollecting = false

    @Volatile
    private var behaviorCollecting = false

    @Volatile
    private var phoneCollecting = false

    /** True while the wear module is collecting. */
    val isWearCollecting: Boolean get() = wearCollecting

    /** True while the behavior module is collecting. */
    val isBehaviorCollecting: Boolean get() = behaviorCollecting

    /** True while the phone module is collecting. */
    val isPhoneCollecting: Boolean get() = phoneCollecting

    /** Start biosignal collection. No-op when the module is absent. */
    suspend fun startWearCollection() {
        val m = wearModule ?: return
        // The module may already be running (a session started it); start()
        // would throw. Either way, ask for collection explicitly: with
        // WearConfig.autoStartPlatformHealth = false this is what starts the
        // synheart-wear reader.
        if (m.status != ai.synheart.core.modules.base.ModuleStatus.RUNNING) m.start()
        m.requestCollection()
        wearCollecting = true
    }

    /** Stop biosignal collection, leaving the module initialized. */
    suspend fun stopWearCollection() {
        val m = wearModule ?: return
        m.stop()
        wearCollecting = false
    }

    /** Start behavioral-interaction collection. */
    suspend fun startBehaviorCollection() {
        val m = behaviorModule ?: return
        m.start()
        behaviorCollecting = true
    }

    /** Stop behavioral-interaction collection, leaving the module initialized. */
    suspend fun stopBehaviorCollection() {
        val m = behaviorModule ?: return
        m.stop()
        behaviorCollecting = false
    }

    /** Start phone motion / context collection. */
    suspend fun startPhoneCollection() {
        val m = phoneModule ?: return
        m.start()
        phoneCollecting = true
    }

    /** Stop phone motion / context collection, leaving the module initialized. */
    suspend fun stopPhoneCollection() {
        val m = phoneModule ?: return
        m.stop()
        phoneCollecting = false
    }

    /**
     * Live stream of behavior events as the host records them.
     *
     * Empty before [initialize]. Recording is done through
     * [behaviorEvents]; this is the read side.
     */
    val behaviorEventStream: Flow<ai.synheart.core.modules.behavior.BehaviorEvent>
        get() = behaviorModule?.eventStreamInstance?.events ?: kotlinx.coroutines.flow.emptyFlow()

    // ── Automatic interaction capture ────────────────────────────────────
    //
    // The Android counterpart of the widget-tree gesture detector the sibling
    // SDKs ship. Android has no equivalent hook, so the
    // host forwards its touch dispatch here and this derives the events.
    //
    // Without it every host reimplements the same gesture bookkeeping — and
    // getting it wrong is easy in one specific way: recording every ACTION_MOVE
    // floods the aggregator, because a single drag dispatches dozens.

    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f
    private var touchTracking = false

    /**
     * Derive behavior events from an Android touch dispatch.
     *
     * Forward every event from your activity and nothing else is required:
     *
     * ```kotlin
     * override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
     *     Synheart.recordTouchEvent(ev)
     *     return super.dispatchTouchEvent(ev)
     * }
     * ```
     *
     * Records one tap on press, and at most one scroll per gesture — measured
     * from press to release, and only when the pointer actually travelled past
     * [TOUCH_SCROLL_THRESHOLD_PX]. Recording per ACTION_MOVE instead would emit
     * dozens of events for one drag and swamp the interaction window.
     *
     * A no-op before [initialize], and the behavior module drops what consent
     * does not cover, so this needs no gating of its own. Safe to call from the
     * UI thread: it only appends to a buffered flow.
     *
     * Touches are a genuine signal, so recording them is safe — and interaction
     * alone is enough to ground the HSI digital axes. Contrast the biosignal
     * push APIs, which must never carry invented readings.
     */
    fun recordTouchEvent(event: android.view.MotionEvent) {
        val sink = behaviorEvents ?: return
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                touchTracking = true
                sink.recordTap(event.x.toDouble(), event.y.toDouble())
            }

            android.view.MotionEvent.ACTION_UP -> {
                if (touchTracking) {
                    val dx = (event.x - touchDownX).toDouble()
                    val dy = (event.y - touchDownY).toDouble()
                    val travelled = kotlin.math.sqrt(dx * dx + dy * dy)
                    if (travelled > TOUCH_SCROLL_THRESHOLD_PX) {
                        sink.recordScroll(travelled)
                    }
                }
                touchTracking = false
            }

            // A gesture the system took over — a parent view claiming the
            // pointer, say. No release will arrive, so drop the tracking rather
            // than attributing the next ACTION_UP's distance to this press.
            android.view.MotionEvent.ACTION_CANCEL -> touchTracking = false
        }
    }

    /** Below this travel, in pixels, a touch is a tap rather than a scroll. */
    const val TOUCH_SCROLL_THRESHOLD_PX: Double = 24.0

    /**
     * The behavior event sink. Call `recordTap`, `recordScroll`, and friends
     * to feed interaction data in; interaction alone is enough to produce an
     * HSI digital axis.
     */
    val behaviorEvents: ai.synheart.core.modules.behavior.BehaviorEventStream?
        get() = behaviorModule?.eventStreamInstance

    /**
     * Whether notification-listener access is granted — required for the
     * behavior module's notification metrics.
     *
     * Android routes this through system settings rather than a runtime
     * permission, so the host has to send the user to
     * [openNotificationListenerSettings] rather than showing a dialog.
     */
    fun checkNotificationListenerEnabled(): Boolean {
        val ctx = context ?: return false
        return try {
            val enabled = android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            enabled.split(":").any { it.contains(ctx.packageName) }
        } catch (e: Exception) {
            SynheartLogger.log("[Synheart] notification listener check failed: ${e.message}")
            false
        }
    }

    /**
     * Open the system screen where the user can grant notification access.
     * There is no in-app path for this permission on Android.
     */
    fun openNotificationListenerSettings() {
        val ctx = context ?: return
        try {
            val intent = android.content.Intent(
                android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            SynheartLogger.log("[Synheart] opening notification settings failed: ${e.message}")
        }
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Consent UI                                                          //
    // ══════════════════════════════════════════════════════════════════ //

    private val consentUIManager = ai.synheart.core.modules.consent.ConsentUIManager()

    /**
     * Install the host's consent UI. Without one, [requestConsent] cannot
     * present anything and returns null — the SDK deliberately ships no
     * built-in consent screen.
     */
    fun setConsentUIProvider(
        provider: ai.synheart.core.modules.consent.ConsentUIProvider?,
    ) {
        consentUIManager.customUIProvider = provider
    }

    /** The consent profiles this app offers, as resolved from the runtime. */
    fun getAvailableConsentProfiles(): List<ai.synheart.core.modules.consent.ConsentProfile> =
        consentModule?.availableProfiles() ?: emptyList()

    /**
     * Present the consent flow through the host's provider and apply the
     * profile the user picked. Returns the selected profile, or null when the
     * user declined or no provider is installed.
     */
    suspend fun requestConsent(): ai.synheart.core.modules.consent.ConsentProfile? {
        val profiles = getAvailableConsentProfiles()
        val selected = consentUIManager.presentConsentFlow(profiles)
        if (selected == null) {
            // Distinguishes "declined" from "never asked" for the next launch.
            denyConsent()
            return null
        }
        consentModule?.applyProfile(selected)
        return selected
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Syni — adaptive on-device agent (gated feature)                     //
    // ══════════════════════════════════════════════════════════════════ //

    private var syniModule: ai.synheart.core.modules.syni.SyniModule? = null

    /**
     * The Syni agent facade, or null until [configureSyni] runs. Gated on
     * `SYNI` consent — the module refuses to chat without it.
     */
    val syni: ai.synheart.core.modules.syni.SyniModule? get() = syniModule

    /**
     * Build the Syni module for this process.
     *
     * Separate from [initialize] because Syni pulls in a model runtime that a
     * host without the feature should not pay for. Pass [cloudConfig] to allow
     * hybrid local/cloud execution.
     */
    fun configureSyni(
        installer: ai.synheart.syni.SyniInstaller? = null,
        cloudConfig: ai.synheart.syni.SyniCloudConfig? = null,
    ): ai.synheart.core.modules.syni.SyniModule? {
        val ctx = context ?: return null
        val consent = consentModule ?: return null
        syniModule = ai.synheart.core.modules.syni.SyniModule(
            context = ctx,
            consent = consent,
            installer = installer,
            cloudConfig = cloudConfig,
        )
        return syniModule
    }

    /**
     * Point Syni at a cloud peer, rebuilding the module so the new config
     * takes effect. Cloud Syni should still be gated on cloud-upload consent
     * by the host, for the same reason the ingest path is.
     */
    fun configureSyniCloud(
        cloudConfig: ai.synheart.syni.SyniCloudConfig,
    ): ai.synheart.core.modules.syni.SyniModule? = configureSyni(cloudConfig = cloudConfig)


    // ══════════════════════════════════════════════════════════════════ //
    // Realtime event stream (via the native stream runtime)               //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * True when the stream callback should auto-route `vendor.*` events
     * through [processVendorEvent]. Set by [startVendorSync], cleared by
     * [stopEventStream]. Other consumers — [onDataDeletionUpdate] — ride the
     * same connection regardless.
     */
    @Volatile
    private var vendorAutoRouteEnabled = false

    // Captured from the config the stream was started with. The runtime's
    // event envelope carries only event-level fields; app id and user id are
    // connection-level, so they are stamped on here before surfacing.
    @Volatile
    private var streamAppId: String = ""

    @Volatile
    private var streamUserId: String = ""

    private val rawStreamEventsFlow =
        kotlinx.coroutines.flow.MutableSharedFlow<
            ai.synheart.core.modules.cloud.RuntimeStreamEvent,
            >(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )

    private val runtimeBehaviorEventsFlow =
        kotlinx.coroutines.flow.MutableSharedFlow<ai.synheart.core.models.BehaviorEventInput>(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )

    /**
     * Every behavior event in the rich form the personal runtime receives it —
     * notification `action` and `source_app`, scroll payload, touch payload —
     * as it is pushed.
     *
     * For a host that feeds a second runtime ([SynheartInstance]), which has no
     * collectors of its own: forward the events it needs with
     * [SynheartInstance.pushBehaviorEvent]. Unlike [behaviorEventStream] this is
     * a facade-level flow: it exists before [initialize] and survives the
     * behavior module being rebuilt, so one collector lasts the process. Events
     * arrive only while behavior collection runs and its consent is granted.
     */
    val runtimeBehaviorEvents: Flow<ai.synheart.core.models.BehaviorEventInput>
        get() = runtimeBehaviorEventsFlow.asSharedFlow()

    private val dataDeletionUpdatesFlow =
        kotlinx.coroutines.flow.MutableSharedFlow<DataDeletionEvent>(
            replay = 0,
            extraBufferCapacity = 16,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )

    /**
     * Raw events as they arrive from the runtime, with the capability-flavored
     * [ai.synheart.core.modules.cloud.DeliveryHint] parsed.
     *
     * Subscribe here rather than [vendorEvents] when you want client-side
     * control over ping-vs-stream delivery: a ping-flavored event arrives
     * payload-less by design and needs a follow-up REST pull before it is
     * worth anything.
     */
    val rawRamenEvents: Flow<ai.synheart.core.modules.cloud.RuntimeStreamEvent>
        get() = rawStreamEventsFlow.asSharedFlow()

    /** Canonical vendor events, emitted after normalization and storage. */
    val vendorEvents: Flow<CanonicalWearableEvent>
        get() = wearModule?.canonicalEvents ?: kotlinx.coroutines.flow.emptyFlow()

    /**
     * Real-time status transitions for [requestDataDeletion]. The cloud
     * publishes one event per lifecycle change, so a host can drop the
     * polling loop over [dataDeletionStatus].
     *
     * Requires an active connection — call [startEventStream] first.
     */
    val onDataDeletionUpdate: Flow<DataDeletionEvent>
        get() = dataDeletionUpdatesFlow.asSharedFlow()

    /**
     * Current stream connection state (`connecting`, `connected`,
     * `disconnected`, `reconnecting`), or null when the runtime is absent.
     */
    val vendorSyncState: String? get() = coreRuntime?.streamState()

    /**
     * Start the streaming connection — the primitive behind every real-time
     * surface (data-deletion updates, vendor sync, future account events).
     *
     * Use this directly when you only want non-vendor events; use
     * [startVendorSync] when you also want vendor data auto-routed through
     * [processVendorEvent].
     *
     * [config] must carry `host`, `port`, `app_id`, `device_id` and `user_id`;
     * `api_key`, `use_tls`, `providers` and `event_types` are optional.
     *
     * Connection-level consent is cloud-upload only — the umbrella "we connect
     * to your cloud" grant. Per-event-type consent is enforced at dispatch.
     */
    fun startEventStream(config: JSONObject) {
        val bridge = coreRuntime
        if (bridge == null) {
            SynheartLogger.log("[Synheart] Cannot start event stream: runtime not initialized")
            return
        }

        streamAppId = config.optString("app_id")
        streamUserId = config.optString("user_id")

        SynheartLogger.log(
            "[Synheart] Starting event stream host=${config.optString("host")}:" +
                "${config.optInt("port")} app_id=$streamAppId user_id=$streamUserId",
        )

        bridge.setStreamCallback { eventJson ->
            try {
                val event = JSONObject(eventJson)
                val eventType = event.optString("event_type")

                // Surface the raw event first, so an app doing its own ping
                // handling sees it before the auto-route below runs.
                rawStreamEventsFlow.tryEmit(
                    ai.synheart.core.modules.cloud.RuntimeStreamEvent.fromRuntimeJson(
                        event,
                        appId = streamAppId,
                        userId = streamUserId,
                    ),
                )

                // Data-deletion events are not vendor data — they have their
                // own typed stream, so return instead of falling through.
                if (eventType.startsWith("user.data_deletion.")) {
                    val payload = event.optString("payload_json")
                        .takeIf { it.isNotEmpty() }
                        ?.let { runCatching { JSONObject(it) }.getOrNull() }
                        ?: JSONObject()
                    dataDeletionUpdatesFlow.tryEmit(
                        DataDeletionEvent.fromRuntimeJson(
                            envelope = event,
                            payload = payload,
                            appId = streamAppId,
                            userId = streamUserId,
                        ),
                    )
                    return@setStreamCallback
                }

                // Skip the auto-route for ping-flavored events: their inline
                // payload is empty by design. Auto-routing would store an empty
                // payload under the event id, which then blocks the real one
                // when the REST pull completes.
                if (event.optString("delivery_hint") == "ping") {
                    SynheartLogger.log(
                        "[Synheart] ping event ${event.optString("provider")}/$eventType " +
                            "— deferring to a rawRamenEvents subscriber",
                    )
                    return@setStreamCallback
                }

                if (!vendorAutoRouteEnabled) return@setStreamCallback

                val payload = event.optString("payload_json")
                    .takeIf { it.isNotEmpty() }
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
                    ?: JSONObject()
                val payloadMap = payload.keys().asSequence().associateWith { payload.opt(it) }

                processVendorEvent(
                    provider = event.optString("provider"),
                    eventType = eventType,
                    payload = payloadMap,
                    eventId = event.optString("event_id"),
                    seq = event.optInt("seq", 0),
                )
            } catch (e: Exception) {
                SynheartLogger.log("[Synheart] stream event parse failed: $e")
            }
        }

        bridge.startStream(config.toString())
    }

    /**
     * Stop the streaming connection. Clears the vendor auto-route flag as a
     * side effect — call [startVendorSync] again to re-enable it.
     */
    fun stopEventStream() {
        SynheartLogger.log("[Synheart] Stopping event stream")
        coreRuntime?.stopStream()
        coreRuntime?.clearStreamCallback()
        vendorAutoRouteEnabled = false
        streamAppId = ""
        streamUserId = ""
    }

    /**
     * Start the connection AND enable vendor-event auto-routing through
     * [processVendorEvent] — [startEventStream] plus one flag on the dispatch
     * layer.
     *
     * Use this when your app pulls vendor data (Whoop / Garmin / Oura /
     * Fitbit) and wants the runtime to normalize and store events as they
     * arrive.
     */
    fun startVendorSync(config: JSONObject) {
        vendorAutoRouteEnabled = true
        startEventStream(config)
    }

    /** Stop the streaming connection. Alias of [stopEventStream]. */
    fun stopVendorSync() = stopEventStream()

    // ══════════════════════════════════════════════════════════════════ //
    // Behavior sessions                                                   //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Open a behavior-only session and return its id.
     *
     * Independent of the main collection session: a host can measure one
     * interaction episode (a task, a screen) without starting biosignal
     * collection.
     */
    suspend fun startBehaviorSession(): String {
        val sessionId = "behavior_${System.currentTimeMillis()}"
        startBehaviorCollection()
        activeBehaviorSessionId = sessionId
        behaviorSessionStartedAtMs = System.currentTimeMillis()
        return sessionId
    }

    @Volatile
    private var activeBehaviorSessionId: String? = null

    @Volatile
    private var behaviorSessionStartedAtMs: Long = 0

    /**
     * Close the behavior session opened by [startBehaviorSession] and return
     * its aggregate metrics. Returns null for an unknown session id.
     */
    suspend fun stopBehaviorSession(sessionId: String): BehaviorSessionResults? {
        if (activeBehaviorSessionId != sessionId) return null
        val durationMs = System.currentTimeMillis() - behaviorSessionStartedAtMs
        val events = behaviorModule?.rawEvents(WindowType.WINDOW_1H) ?: emptyList()
        stopBehaviorCollection()
        activeBehaviorSessionId = null
        behaviorSessionStartedAtMs = 0
        return BehaviorSessionResults.fromEvents(
            sessionId = sessionId,
            durationMs = durationMs,
            events = events,
        )
    }

    // ══════════════════════════════════════════════════════════════════ //
    // Bridge lifecycle                                                    //
    // ══════════════════════════════════════════════════════════════════ //

    /**
     * Make sure a runtime bridge exists, creating one from [config] if the SDK
     * has not been initialized yet.
     *
     * For hosts that need the runtime before a full [initialize] — a cold-boot
     * baseline restore, say. Returns true when a live bridge is available.
     */
    fun ensureRuntimeBridge(config: SynheartConfig, dataDir: String? = null): Boolean {
        if (coreRuntime != null) return true
        val resolved = synheartConfig ?: config
        coreRuntime = CoreRuntimeBridge.create(
            ai.synheart.core.config.buildRuntimeConfigMap(
                resolved,
                dataDir = dataDir ?: context?.filesDir?.absolutePath,
            ).toString(),
        )
        if (coreRuntime != null) syncSubjectFromNative()
        return coreRuntime != null
    }

    /**
     * Whether a feature is fully operational — activated by the developer,
     * consented by the user, allowed by the capability token, and with a
     * session running. All four have to hold.
     */
    fun isFeatureOperational(feature: SynheartFeature): Boolean {
        val activated = activationManager?.isActivated(feature) ?: false
        return activated &&
            hasConsentForFeature(feature) &&
            isCapabilityAllowed(feature) &&
            isRunning
    }

}
