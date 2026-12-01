package org.metalmind.wireplug.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.metalmind.wireplug.data.AppState
import org.metalmind.wireplug.data.ConfigStore
import org.metalmind.wireplug.data.ContainerSelection
import org.metalmind.wireplug.data.CertUnpinned
import org.metalmind.wireplug.data.UnraidClient
import org.metalmind.wireplug.data.UnraidException
import org.metalmind.wireplug.data.UnraidPlan
import org.metalmind.wireplug.data.UnraidSettings
import org.metalmind.wireplug.data.UnraidContainer
import org.metalmind.wireplug.data.parseAllowedIps
import org.metalmind.wireplug.net.LocalNetwork

/**
 * The Unraid server and the app ports to forward. Listing containers needs a
 * live request, which the Java network stack can only make on the home
 * network: the WireGuard tunnel is userspace inside the Go engine. Forwards
 * this screen creates work in both modes, because they are ordinary forwards.
 */
@Composable
fun UnraidScreen(store: ConfigStore, back: () -> Unit) {
    val ctx = LocalContext.current
    val cfg by store.config.collectAsState()
    val home by AppState.homeCheck.collectAsState()
    val saved = store.current.unraid

    var baseUrl by rememberSaveable { mutableStateOf(saved.baseUrl) }
    var apiKey by rememberSaveable { mutableStateOf(saved.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingPin by remember { mutableStateOf<String?>(null) }
    var containers by remember { mutableStateOf<List<UnraidContainer>?>(null) }
    var skipped by remember { mutableStateOf<List<String>>(emptyList()) }
    val scope = rememberCoroutineScope()
    val lanLauncher = rememberLanPermissionLauncher { }

    val allowed = parseAllowedIps(cfg.tunnel.allowedIPs)
    val selections = cfg.unraid.selections.map { it.key }.toSet()
    val serverIp = remember(containers, cfg.unraid.baseUrl) {
        containers?.let { UnraidClient.serverIp(it, cfg.unraid.baseUrl) } ?: ""
    }
    val canReach = home.mode == "home" && LocalNetwork.isAllowed(ctx)

    fun settingsWith() = UnraidSettings(
        baseUrl = baseUrl.trim().trimEnd('/'),
        apiKey = apiKey.trim(),
        pinnedCert = store.current.unraid.pinnedCert,
        selections = store.current.unraid.selections,
        lastSync = store.current.unraid.lastSync,
    )

    /** Fetches, replans the forwards and stores both. Runs off the main thread. */
    suspend fun sync(s: UnraidSettings): List<UnraidContainer> {
        val list = UnraidClient(s.baseUrl, s.apiKey, s.pinnedCert).fetchContainers()
        val ip = UnraidClient.serverIp(list, s.baseUrl)
        val res = UnraidPlan.planForwards(
            containers = list,
            selections = s.selections,
            existing = store.current.forwards,
            serverIp = ip,
            allowed = allowed,
            proxyPort = store.current.proxy.port,
            proxyEnabled = store.current.proxy.enabled,
        )
        store.update { c ->
            c.copy(forwards = res.forwards, unraid = s.copy(lastSync = System.currentTimeMillis()))
        }
        skipped = res.notes
        return list
    }

    fun refresh() {
        val s = settingsWith()
        if (!s.isConfigured) { error = "Enter the server address and API key first"; return }
        busy = true
        error = null
        note = null
        scope.launch {
            try {
                containers = withContext(Dispatchers.IO) { sync(s) }
                note = "Listed ${containers?.size ?: 0} containers"
            } catch (e: CertUnpinned) {
                pendingPin = e.fingerprint
            } catch (e: UnraidException) {
                error = e.message
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    /** Applies a checkbox change and re-plans with whatever was last listed. */
    fun toggle(container: String, port: Int, on: Boolean) {
        val cur = store.current.unraid
        val next = if (on) cur.selections + ContainerSelection(container, port)
        else cur.selections.filterNot { it.container == container && it.port == port }
        val listed = containers
        if (listed == null) {
            store.update { c -> c.copy(unraid = c.unraid.copy(selections = next)) }
            return
        }
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { sync(cur.copy(selections = next)) }
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                busy = false
            }
        }
    }

    ScreenScaffold("Unraid", back, actions = {
        SaveButton {
            val url = baseUrl.trim().trimEnd('/')
            error = when {
                url.isEmpty() && apiKey.isNotBlank() -> "Enter the server address"
                url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://") ->
                    "Start the address with http:// or https://"
                else -> null
            }
            if (error == null) {
                store.update { c ->
                    c.copy(unraid = c.unraid.copy(baseUrl = url, apiKey = apiKey.trim()))
                }
                back()
            }
        }
    }) {
        InfoNote(
            "WirePlug reads the container list straight from Unraid's API, so " +
                "you can pick which app ports to forward instead of typing addresses. " +
                "Listing needs the home network; the forwards it creates work everywhere."
        )
        SectionLabel("Server")
        Field(
            "Server address", baseUrl, { baseUrl = it },
            placeholder = "https://192.168.1.5",
            supporting = "The same address as the Unraid web interface, with no /graphql",
        )
        Field(
            "API key", apiKey, { apiKey = it }, mono = true,
            visual = if (showKey) androidx.compose.ui.text.input.VisualTransformation.None
            else PasswordVisualTransformation(),
            supporting = "Create it in Settings → Management Access → API Keys with the VIEWER role",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showKey = !showKey }) { Text(if (showKey) "Show" else "Hide") }
            OutlinedButton(enabled = !busy, onClick = {
                note = null
                scope.launch {
                    val s = settingsWith()
                    if (!s.isConfigured) { error = "Enter the server address and API key first"; return@launch }
                    busy = true
                    error = null
                    try {
                        val n = withContext(Dispatchers.IO) {
                            UnraidClient(s.baseUrl, s.apiKey, s.pinnedCert).probe()
                        }
                        note = "Connected: $n containers"
                    } catch (e: CertUnpinned) {
                        pendingPin = e.fingerprint
                    } catch (e: Exception) {
                        error = e.message ?: e.javaClass.simpleName
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Test connection") }
        }
        error?.let { ErrorNote(it) }
        note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

        SectionLabel("Docker apps")
        if (!canReach) {
            InfoNote("On your home network with local network access allowed to list containers.")
            if (home.mode == "home" && !LocalNetwork.isAllowed(ctx)) {
                OutlinedButton(onClick = { lanLauncher() }) { Text("Allow local network access") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(enabled = canReach && !busy, onClick = { refresh() }) { Text("Refresh") }
            if (busy) CircularProgressIndicator(Modifier.padding(start = 4.dp))
            if (cfg.unraid.lastSync > 0 && containers == null) {
                Text(
                    "Last sync ${java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US).format(java.util.Date(cfg.unraid.lastSync))}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (serverIp.isNotEmpty()) {
            Text(
                "Server address in use: $serverIp · allowed IPs ${if (allowed.isEmpty()) "not set" else allowed.joinToString()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val listed = containers
        if (listed == null) {
            Text("Not listed yet.", style = MaterialTheme.typography.bodyMedium)
        } else {
            skipped.forEach { Text("Skipped: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            listed.sortedBy { it.name }.forEachIndexed { i, c ->
                if (i > 0) HorizontalDivider()
                val opts = UnraidPlan.optionsFor(c, serverIp, allowed)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                ) {
                    Text(c.name, style = MaterialTheme.typography.titleMedium)
                    if (!c.running) {
                        Text(c.state.lowercase(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (opts.isEmpty()) {
                        Text("No TCP ports", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    opts.forEach { (port, res) ->
                        val t = res.target
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = res.ok && c.running) {
                                    toggle(c.name, port, !selections.contains("${c.name}:$port"))
                                }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = selections.contains("${c.name}:$port"),
                                onCheckedChange = { on -> toggle(c.name, port, on) },
                                enabled = res.ok && c.running,
                            )
                            Column(Modifier.weight(1f)) {
                                Text("$port", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                                Text(
                                    if (t != null) "→ ${t.ip}:${t.port}  (${t.how})" else res.reason,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (t != null) MaterialTheme.colorScheme.onSurfaceVariant
                                    else MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingPin?.let { fp ->
        AlertDialog(
            onDismissRequest = { pendingPin = null },
            title = { Text("Trust this certificate?") },
            text = {
                Column {
                    Text(
                        "Unraid uses a self-signed certificate that no authority vouches for. " +
                            "Confirm this fingerprint once and WirePlug pins it, so a later " +
                            "substitution is rejected.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        fp.chunked(2).joinToString(":"),
                        Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    store.update { c -> c.copy(unraid = c.unraid.copy(pinnedCert = fp)) }
                    pendingPin = null
                    refresh()
                }) { Text("Trust") }
            },
            dismissButton = { TextButton(onClick = { pendingPin = null }) { Text("Cancel") } },
        )
    }
}
