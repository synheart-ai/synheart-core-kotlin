package ai.synheart.core.example.sdk

import ai.synheart.core.Synheart
import ai.synheart.core.config.SynheartFeature
import ai.synheart.core.config.SynheartNativeException
import ai.synheart.core.sync.SpaceInsights
import ai.synheart.core.sync.SpaceInsightsSpan
import ai.synheart.core.sync.SpaceTimeline
import ai.synheart.core.sync.SyncOperation
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Duration
import java.time.Instant

/**
 * Sync space and HSI sharing between a person's devices.
 *
 * The order a host follows: sync enabled in the config, cloud-upload consent
 * and a registered device, then create or join a space, then turn sharing on.
 * [Synheart.checkSyncReadiness] names the first of those that is missing.
 */
class SpaceController(private val scope: CoroutineScope) {

    data class Device(val id: String, val name: String, val revoked: Boolean)

    var busy: String? by mutableStateOf(null)
        private set
    var error: String? by mutableStateOf(null)
        private set
    var readiness: String by mutableStateOf("unknown")
        private set
    var spaceId: String? by mutableStateOf(null)
        private set

    /** Shown once, right after the space is created; the SDK does not keep it. */
    var recoveryKey: String? by mutableStateOf(null)
        private set
    var pairingToken: String? by mutableStateOf(null)
        private set
    var pairingExpiresAt: Instant? by mutableStateOf(null)
        private set
    var devices: List<Device> by mutableStateOf(emptyList())
        private set
    var sharing: Boolean by mutableStateOf(false)
        private set
    var timeline: SpaceTimeline? by mutableStateOf(null)
        private set
    var insights: SpaceInsights? by mutableStateOf(null)
        private set

    val supported: Boolean get() = Synheart.spaceSharingSupported

    /**
     * Call after every `initialize()`. The runtime does not remember that
     * sharing is on, so the host keeps the person's choice and applies it.
     */
    fun restore(context: Context) {
        Synheart.activate(SynheartFeature.SYNSYNC)
        refreshLocal()
        if (spaceId != null && wantsSharing(context)) {
            run("Turning sharing on") { sharing = Synheart.setSpaceSharing(true) == true }
        }
    }

    fun create() = run("Creating the space") {
        val space = Synheart.syncCreateSpace(Build.MODEL)
        recoveryKey = space?.text("recovery_key")
        loadDevices()
    }

    fun pair() = run("Making a code") {
        val pairing = Synheart.syncGeneratePairing()
        pairingToken = pairing?.text("token")
        pairingExpiresAt = pairing?.optLong("expires_in", 0)?.takeIf { it > 0 }
            ?.let { Instant.now().plusSeconds(it) }
    }

    fun join(token: String) = run("Joining the space") {
        Synheart.syncJoinSpace(token.trim(), Build.MODEL)
        loadDevices()
    }

    fun setSharing(context: Context, on: Boolean) =
        run(if (on) "Turning sharing on" else "Turning sharing off") {
            sharing = Synheart.setSpaceSharing(on) == true
            prefs(context).edit().putBoolean(KEY_SHARING, sharing).apply()
        }

    /** Runs the exchange now, then reads what the local timeline holds. */
    fun refresh() = run("Refreshing") {
        if (sharing) Synheart.spaceSyncNow()
        if (spaceId != null) loadDevices()
        insights = Synheart.spaceInsights(SpaceInsightsSpan.DAY, maxFacts = 5)
    }

    fun leave(context: Context) = run("Leaving the space") {
        Synheart.syncLeaveSpace()
        prefs(context).edit().remove(KEY_SHARING).apply()
        sharing = false
        recoveryKey = null
        pairingToken = null
        devices = emptyList()
    }

    fun reset() {
        busy = null
        error = null
        spaceId = null
        recoveryKey = null
        pairingToken = null
        devices = emptyList()
        sharing = false
        timeline = null
        insights = null
    }

    /** Local reads only, so it is cheap to call while the screen is open. */
    fun refreshLocal() {
        readiness = Synheart.checkSyncReadiness(SyncOperation.SYNC_NOW).code.name.lowercase()
        spaceId = runCatching { Synheart.syncStatus()?.syncSpaceId }.getOrNull()
        timeline = runCatching {
            val now = Instant.now()
            Synheart.spaceTimeline(from = now.minus(Duration.ofHours(24)), to = now)
        }.getOrNull()
    }

    /** For the screen's first frame: local state, then any missing names. */
    fun open() {
        refreshLocal()
        scope.launch { nameNewDevices() }
    }

    /** A device that joined after the last roster read has windows but no name. */
    private suspend fun nameNewDevices() {
        val known = devices.map { it.id }
        if (spaceId == null || timeline?.series.orEmpty().all { it.origin in known }) return
        try {
            loadDevices()
        } catch (_: SynheartNativeException) {
            // Offline: the rows keep showing ids until the next refresh.
        }
    }

    private suspend fun loadDevices() {
        val rows = Synheart.syncListDevices()?.optJSONArray("devices") ?: return
        devices = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.map {
            Device(
                id = it.text("device_id").orEmpty(),
                name = it.text("device_name") ?: "Unnamed device",
                revoked = it.optBoolean("revoked"),
            )
        }
    }

    private fun run(label: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = label
        error = null
        scope.launch {
            try {
                block()
            } catch (e: SynheartNativeException) {
                // The code is the stable part: CONFIGURATION_MISSING,
                // DEVICE_REGISTRATION_REQUIRED, PAIRING_INVALID and so on.
                error = "$label failed: ${e.error.code}\n${e.error.message}"
            } catch (e: Exception) {
                error = "$label failed: ${e.message ?: e}"
            } finally {
                busy = null
                refreshLocal()
                nameNewDevices()
            }
        }
    }

    private fun wantsSharing(context: Context) = prefs(context).getBoolean(KEY_SHARING, false)

    private fun prefs(context: Context) =
        context.getSharedPreferences("synheart_example_space", Context.MODE_PRIVATE)

    private fun JSONObject.text(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

    private companion object {
        const val KEY_SHARING = "sharing"
    }
}
