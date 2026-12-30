package ai.synheart.core.example.screens

import ai.synheart.core.example.sdk.SpaceController
import ai.synheart.core.example.sdk.SynheartController
import ai.synheart.core.example.ui.ConsentToggle
import ai.synheart.core.example.ui.ErrorBanner
import ai.synheart.core.example.ui.KeyValueRow
import ai.synheart.core.example.ui.PillTone
import ai.synheart.core.example.ui.SectionCard
import ai.synheart.core.example.ui.StatusPill
import ai.synheart.core.sync.SpaceTimelineSeries
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Create or join a sync space, then share HSI between its devices. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpaceScreen(c: SynheartController, padding: PaddingValues) {
    val space = c.space
    val context = LocalContext.current
    var code by rememberSaveable { mutableStateOf("") }
    val idle = space.busy == null
    val inSpace = space.spaceId != null

    LaunchedEffect(Unit) { space.open() }

    Column(Modifier.padding(padding)) {
        TopAppBar(title = { Text("Space") })
        LazyColumn(Modifier.fillMaxWidth().padding(16.dp)) {
            space.error?.let { item { ErrorBanner(it) } }

            item {
                SectionCard(
                    title = "Sync space",
                    subtitle = space.busy ?: "The devices of one person. Needs cloud-upload " +
                        "consent and a registered device.",
                    trailing = {
                        StatusPill(
                            if (inSpace) "joined" else "none",
                            if (inSpace) PillTone.GOOD else PillTone.NEUTRAL,
                        )
                    },
                ) {
                    Column {
                        KeyValueRow("readiness", space.readiness)
                        KeyValueRow("space", space.spaceId ?: "—")
                        if (inSpace) {
                            InSpace(space, idle, onLeave = { space.leave(context) })
                        } else {
                            Button("Create a space", idle) { space.create() }
                            OutlinedTextField(
                                value = code,
                                onValueChange = { code = it },
                                label = { Text("Pairing code") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button("Join with this code", idle && code.isNotBlank()) {
                                space.join(code)
                                code = ""
                            }
                        }
                    }
                }
            }

            item {
                SectionCard(
                    title = "HSI sharing",
                    subtitle = "Windows travel end-to-end encrypted, sealed per quarter hour, " +
                        "so new ones can take 15 minutes to arrive.",
                ) {
                    Column {
                        ConsentToggle(
                            title = "Share with my other devices",
                            description = if (space.supported) {
                                "The runtime forgets this at exit, so the app turns it on " +
                                    "again at every launch."
                            } else {
                                "Not supported here: needs Android 12 and runtime 0.47.0."
                            },
                            value = space.sharing,
                            onChanged = {
                                if (idle && inSpace && space.supported) space.setSharing(context, it)
                            },
                        )
                        Button("Share now and refresh", idle) { space.refresh() }
                    }
                }
            }

            item {
                SectionCard(
                    title = "Last 24 hours, by device",
                    subtitle = "Read from the local timeline. A device appears once one of " +
                        "its windows has arrived.",
                ) {
                    Column {
                        val series = space.timeline?.series.orEmpty()
                        if (series.isEmpty()) Text("No windows yet.")
                        series.forEachIndexed { i, s ->
                            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 10.dp))
                            SeriesRows(s, space.devices)
                        }
                    }
                }
            }

            item {
                SectionCard(
                    title = "Today's insights",
                    subtitle = "Facts across the space. Most kinds need several days of history.",
                ) {
                    Column {
                        val facts = space.insights?.facts.orEmpty()
                        if (facts.isEmpty()) Text("None yet.")
                        facts.forEach {
                            KeyValueRow(it.member, listOfNotNull(it.kind, it.direction, it.scope).joinToString(" · "))
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun InSpace(space: SpaceController, idle: Boolean, onLeave: () -> Unit) {
    space.recoveryKey?.let {
        Text("Recovery key, shown once:", fontWeight = FontWeight.SemiBold)
        SelectionContainer { Text(it) }
    }
    space.devices.filterNot { it.revoked }.forEach { KeyValueRow("device", it.name) }
    Button("Make a pairing code", idle) { space.pair() }
    space.pairingToken?.let {
        SelectionContainer { Text(it, fontWeight = FontWeight.SemiBold) }
        space.pairingExpiresAt?.let { at ->
            Text("Valid until ${TIME.format(at.atZone(ZoneId.systemDefault()))}, for one device.")
        }
    }
    OutlinedButton(onClick = onLeave, enabled = idle, modifier = Modifier.fillMaxWidth()) {
        Text("Leave this space")
    }
}

@Composable
private fun SeriesRows(series: SpaceTimelineSeries, devices: List<SpaceController.Device>) {
    val name = devices.firstOrNull { it.id == series.origin }?.name ?: series.origin
    Text(
        if (series.thisDevice) "$name (this device)" else name,
        fontWeight = FontWeight.SemiBold,
    )
    if (series.members.isEmpty()) Text("No readings in this period.")
    series.members.toSortedMap().forEach { (member, points) ->
        val last = points.lastOrNull() ?: return@forEach
        KeyValueRow(
            member,
            String.format(
                Locale.US,
                "%.2f at %s · %d windows",
                last.mean,
                TIME.format(last.start.atZone(ZoneId.systemDefault())),
                points.sumOf { it.count },
            ),
        )
    }
}

@Composable
private fun Button(label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    ) { Text(label) }
}

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
