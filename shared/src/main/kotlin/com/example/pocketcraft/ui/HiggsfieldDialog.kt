package com.example.pocketcraft.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.integrations.HiggsfieldAuthMode
import com.example.pocketcraft.integrations.HiggsfieldClient
import com.example.pocketcraft.integrations.HiggsfieldToolInfo
import com.example.pocketcraft.platform.LocalPlatformHooks
import kotlinx.coroutines.launch
import java.io.File

private enum class HfTab(val label: String) {
    GENERATOR("Hintergrund AI"),
    MCP_TOOLS("MCP Tools"),
    ACCOUNT("Account & API"),
}

/**
 * Dialog für die Higgsfield-Schnittstelle:
 * - OAuth 2.0 Account-Login direkt zu `https://mcp.higgsfield.ai/mcp` (+ API-Key / Token Fallback)
 * - Schneller Hintergrund-Generator (inkl. Presets für Gitarrenvideos) + 1-Klick „Als Hintergrund setzen“
 * - Vollständiger MCP-Tool-Browser (`tools/list` + `tools/call` mit JSON-Argumenten)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HiggsfieldDialog(
    engine: ProjectEngine,
    onClose: () -> Unit,
) {
    val platform = LocalPlatformHooks.current
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(HiggsfieldClient.loadConfig(platform.appDataDir)) }
    var activeTab by remember { mutableStateOf(if (config.isConnected) HfTab.GENERATOR else HfTab.ACCOUNT) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    // Generator-Felder
    var prompt by remember { mutableStateOf("Magischer Sternenhimmel mit Polarlichtern und sanftem Bühnennebel, kinoreife Beleuchtung, 4k") }
    var mediaType by remember { mutableStateOf("image") }
    var generatedFile by remember { mutableStateOf<File?>(null) }

    // MCP-Tools
    var tools by remember { mutableStateOf<List<HiggsfieldToolInfo>>(emptyList()) }
    var selectedTool by remember { mutableStateOf<HiggsfieldToolInfo?>(null) }
    var toolArgsJson by remember { mutableStateOf("{}") }
    var toolOutput by remember { mutableStateOf<String?>(null) }

    // Account-/API-Felder
    var endpoint by remember { mutableStateOf(config.mcpEndpoint) }
    var apiKeyId by remember { mutableStateOf(config.apiKeyId) }
    var apiKeySecret by remember { mutableStateOf(config.apiKeySecret) }
    var bearerToken by remember { mutableStateOf(config.manualBearerToken) }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = Color(0xFF0F1420),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 680.dp)
                .border(1.dp, Color(0xFF28344E), RoundedCornerShape(16.dp)),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            "✨ Higgsfield MCP",
                            color = Color(0xFF00E5FF),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Text(
                            if (config.isConnected) "● Verbunden (${config.authMode.label})" else "○ Nicht verbunden",
                            color = if (config.isConnected) Color(0xFF4ADE80) else Color(0xFF94A3B8),
                            fontSize = 11.sp,
                        )
                    }
                    Text(
                        "✕",
                        color = Color(0xFFE2E8F0),
                        fontSize = 16.sp,
                        modifier = Modifier.clickable { onClose() }.padding(6.dp),
                    )
                }

                // Tabs
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HfTab.entries.forEach { tab ->
                        SmallActionChip(tab.label, activeTab == tab) { activeTab = tab }
                    }
                }

                // Statusmeldung
                statusText?.let { msg ->
                    Surface(color = Color(0xFF162235), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Text(msg, color = Color(0xFF80DEEA), fontSize = 11.sp, modifier = Modifier.padding(8.dp))
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (activeTab) {
                        HfTab.ACCOUNT -> {
                            Button(
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        val res = HiggsfieldClient.startOAuthLogin(
                                            appDataDir = platform.appDataDir,
                                            endpoint = endpoint.trim().ifBlank { "https://mcp.higgsfield.ai/mcp" },
                                            preferCustomScheme = platform.isMobile,
                                            openBrowser = { platform.openBrowserUrl(it) },
                                            onStatus = { statusText = it },
                                        )
                                        busy = false
                                        res.onSuccess {
                                            config = it
                                            statusText = "✓ Mit Higgsfield Account verbunden!"
                                            activeTab = HfTab.GENERATOR
                                        }.onFailure {
                                            statusText = "⚠ ${it.message}"
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF05080F)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("🔐 Mit Higgsfield Account einloggen (OAuth)", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                            }

                            OutlinedTextField(
                                value = endpoint,
                                onValueChange = { endpoint = it },
                                label = { Text("MCP-Endpoint URL", fontSize = 11.sp) },
                                singleLine = true,
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            Text(
                                "Alternativ: Cloud API-Key (cloud.higgsfield.ai)",
                                color = Color(0xFFCBD5E1),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            OutlinedTextField(
                                value = apiKeyId,
                                onValueChange = { apiKeyId = it },
                                label = { Text("API Key ID", fontSize = 11.sp) },
                                singleLine = true,
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = apiKeySecret,
                                onValueChange = { apiKeySecret = it },
                                label = { Text("API Key Secret", fontSize = 11.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = bearerToken,
                                onValueChange = { bearerToken = it },
                                label = { Text("Oder manuelles Bearer-Token (optional)", fontSize = 11.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallActionChip("💾 Speichern (API-Key)", active = true) {
                                    val mode = when {
                                        bearerToken.isNotBlank() -> HiggsfieldAuthMode.BEARER_TOKEN
                                        apiKeyId.isNotBlank() && apiKeySecret.isNotBlank() -> HiggsfieldAuthMode.API_KEY
                                        else -> config.authMode
                                    }
                                    val next = config.copy(
                                        mcpEndpoint = endpoint.trim().ifBlank { "https://mcp.higgsfield.ai/mcp" },
                                        authMode = mode,
                                        apiKeyId = apiKeyId.trim(),
                                        apiKeySecret = apiKeySecret.trim(),
                                        manualBearerToken = bearerToken.trim(),
                                    )
                                    HiggsfieldClient.saveConfig(platform.appDataDir, next)
                                    config = next
                                    statusText = "✓ Zugangsdaten gespeichert."
                                }
                                if (config.isConnected) {
                                    SmallActionChip("💰 Credits prüfen", active = false) {
                                        busy = true
                                        scope.launch {
                                            val r = HiggsfieldClient.fetchBalance(platform.appDataDir)
                                            busy = false
                                            statusText = r.getOrElse { "⚠ ${it.message}" }
                                        }
                                    }
                                    SmallActionChip("🚪 Logout", active = false) {
                                        config = HiggsfieldClient.logout(platform.appDataDir)
                                        statusText = "Abgemeldet."
                                    }
                                }
                            }
                        }

                        HfTab.GENERATOR -> {
                            Text("Schnell-Presets für Gitarrenvideos:", color = Color(0xFF94A3B8), fontSize = 11.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(
                                    "Sternenhimmel & Rentiere" to "Magical starry night sky with reindeer silhouettes and gentle aurora borealis, cinematic atmosphere, soft depth of field",
                                    "Neon-Konzertbühne" to "Moody neon concert stage with warm spotlights, subtle haze and guitar amplifier bokeh",
                                    "Akustik-Studio" to "Cozy wooden acoustic guitar studio with warm Edison bulbs, bookshelves and soft rim light",
                                    "Cyberpunk-Dach" to "Night rooftop overlooking glowing cyberpunk skyline with soft purple and cyan reflections",
                                ).forEach { (title, presetPrompt) ->
                                    SmallActionChip(title, false) { prompt = presetPrompt }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SmallActionChip("🖼️ Bild", mediaType == "image") { mediaType = "image" }
                                SmallActionChip("🎞️ Video", mediaType == "video") { mediaType = "video" }
                            }
                            OutlinedTextField(
                                value = prompt,
                                onValueChange = { prompt = it },
                                label = { Text("Hintergrund beschreiben", fontSize = 11.sp) },
                                minLines = 3,
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                enabled = !busy && config.isConnected && prompt.isNotBlank(),
                                onClick = {
                                    busy = true
                                    generatedFile = null
                                    val ratio = engine.project.aspectRatio.cliAlias.takeIf { it != "free" } ?: "9:16"
                                    scope.launch {
                                        val res = HiggsfieldClient.generateBackgroundMedia(
                                            appDataDir = platform.appDataDir,
                                            prompt = prompt.trim(),
                                            mediaType = mediaType,
                                            aspectRatio = ratio,
                                            onStatus = { statusText = it },
                                        )
                                        busy = false
                                        res.onSuccess { file ->
                                            generatedFile = file
                                            statusText = "✓ Fertig: ${file.name}"
                                        }.onFailure {
                                            statusText = "⚠ ${it.message}"
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF05080F)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (busy) "Generiere…" else "✨ Mit Higgsfield generieren", fontWeight = FontWeight.ExtraBold)
                            }
                            generatedFile?.let { file ->
                                Button(
                                    onClick = {
                                        if (mediaType == "video") engine.setBackgroundVideo(file.absolutePath)
                                        else engine.setBackgroundImage(file.absolutePath)
                                        engine.statusBanner = "✓ Higgsfield-Hintergrund aktiviert: ${file.name}"
                                        onClose()
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFB300), contentColor = Color.Black),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("🪄 Als Video-Hintergrund setzen", fontWeight = FontWeight.ExtraBold)
                                }
                            }
                        }

                        HfTab.MCP_TOOLS -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SmallActionChip("🔄 Tools laden", active = true) {
                                    busy = true
                                    scope.launch {
                                        val r = HiggsfieldClient.listTools(platform.appDataDir)
                                        busy = false
                                        r.onSuccess { list ->
                                            tools = list
                                            selectedTool = list.firstOrNull()
                                            statusText = "✓ ${list.size} MCP-Tools geladen."
                                        }.onFailure {
                                            statusText = "⚠ ${it.message}"
                                        }
                                    }
                                }
                            }
                            if (tools.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    tools.take(30).forEach { tool ->
                                        SmallActionChip(
                                            label = tool.name.removePrefix("HIGGSFIELD_MCP_").take(26),
                                            active = selectedTool?.name == tool.name,
                                            onClick = { selectedTool = tool },
                                        )
                                    }
                                }
                                selectedTool?.let { t ->
                                    Text(t.description.ifBlank { t.name }, color = Color(0xFF94A3B8), fontSize = 10.5.sp)
                                    OutlinedTextField(
                                        value = toolArgsJson,
                                        onValueChange = { toolArgsJson = it },
                                        label = { Text("JSON Argumente", fontSize = 11.sp) },
                                        minLines = 3,
                                        colors = darkFieldColors(),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Button(
                                        enabled = !busy,
                                        onClick = {
                                            busy = true
                                            scope.launch {
                                                val r = HiggsfieldClient.callTool(platform.appDataDir, t.name, toolArgsJson)
                                                busy = false
                                                r.onSuccess { res ->
                                                    toolOutput = res.text + if (res.mediaUrls.isNotEmpty()) "\n\nURLs:\n" + res.mediaUrls.joinToString("\n") else ""
                                                }.onFailure {
                                                    toolOutput = "⚠ ${it.message}"
                                                }
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF05080F)),
                                    ) {
                                        Text("▶ Tool ausführen", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                            toolOutput?.let { out ->
                                Text(
                                    text = out,
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF080B12), RoundedCornerShape(8.dp))
                                        .padding(8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun darkFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    focusedBorderColor = Color(0xFF00E5FF),
    unfocusedBorderColor = Color(0xFF2D3748),
    focusedLabelColor = Color(0xFF00E5FF),
    unfocusedLabelColor = Color(0xFF94A3B8),
)
