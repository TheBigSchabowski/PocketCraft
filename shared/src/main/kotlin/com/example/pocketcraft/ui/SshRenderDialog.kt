package com.example.pocketcraft.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.example.pocketcraft.integrations.SshAuthMode
import com.example.pocketcraft.integrations.SshRemoteRenderer
import com.example.pocketcraft.integrations.SshRenderProfile
import com.example.pocketcraft.platform.LocalPlatformHooks
import kotlinx.coroutines.launch

/**
 * Dialog zur Konfiguration von SSH-Render-Servern (PC, Laptop oder Hostinger VPS).
 * Ermöglicht Verbindungstest inkl. Werkzeug-Diagnose (`pocketcraft`, `ffmpeg`, `rembg`/`mediapipe`)
 * sowie den direkten Start des Remote-Exports.
 */
@Composable
fun SshRenderDialog(
    engine: ProjectEngine,
    onRemoteExport: (SshRenderProfile) -> Unit,
    onClose: () -> Unit,
) {
    val platform = LocalPlatformHooks.current
    val scope = rememberCoroutineScope()

    var profiles by remember {
        mutableStateOf(
            SshRemoteRenderer.loadProfiles(platform.appDataDir).ifEmpty {
                listOf(SshRenderProfile(name = "Mein PC / Laptop"))
            },
        )
    }
    var selectedId by remember { mutableStateOf(profiles.first().id) }
    val active = profiles.firstOrNull { it.id == selectedId } ?: profiles.first()

    var name by remember(selectedId) { mutableStateOf(active.name) }
    var host by remember(selectedId) { mutableStateOf(active.host) }
    var port by remember(selectedId) { mutableStateOf(active.port.toString()) }
    var username by remember(selectedId) { mutableStateOf(active.username) }
    var authMode by remember(selectedId) { mutableStateOf(active.authMode) }
    var password by remember(selectedId) { mutableStateOf(active.password) }
    var privateKeyText by remember(selectedId) { mutableStateOf(active.privateKeyText) }
    var privateKeyPath by remember(selectedId) { mutableStateOf(active.privateKeyPath) }
    var passphrase by remember(selectedId) { mutableStateOf(active.passphrase) }
    var remoteWorkDir by remember(selectedId) { mutableStateOf(active.remoteWorkDir) }
    var remoteCmd by remember(selectedId) { mutableStateOf(active.remotePocketCraftCmd) }
    var remoteSegCmd by remember(selectedId) { mutableStateOf(active.remoteSegmenterCmd) }

    var diagSummary by remember { mutableStateOf<String?>(null) }
    var diagDetails by remember { mutableStateOf<String?>(null) }
    var generatedPubKey by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun currentEdited(): SshRenderProfile = SshRenderProfile(
        id = active.id,
        name = name.trim().ifBlank { "SSH-Worker" },
        host = host.trim(),
        port = port.toIntOrNull()?.coerceIn(1, 65535) ?: 22,
        username = username.trim(),
        authMode = authMode,
        password = password,
        privateKeyText = privateKeyText,
        privateKeyPath = privateKeyPath.trim(),
        passphrase = passphrase,
        remoteWorkDir = remoteWorkDir.trim().ifBlank { "~/pocketcraft-jobs" },
        remotePocketCraftCmd = remoteCmd.trim().ifBlank { "pocketcraft" },
        remoteSegmenterCmd = remoteSegCmd.trim(),
    )

    fun persistCurrent(): SshRenderProfile {
        val edited = currentEdited()
        val updated = profiles.map { if (it.id == edited.id) edited else it }
        profiles = updated
        SshRemoteRenderer.saveProfiles(platform.appDataDir, updated)
        return edited
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = Color(0xFF0F1420),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 700.dp)
                .border(1.dp, Color(0xFF28344E), RoundedCornerShape(16.dp)),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "🖥️ SSH Remote-Render (PC / Server)",
                        color = Color(0xFF00E5FF),
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        "✕",
                        color = Color(0xFFE2E8F0),
                        fontSize = 16.sp,
                        modifier = Modifier.clickable { onClose() }.padding(6.dp),
                    )
                }

                // Profil-Auswahl
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    profiles.forEach { p ->
                        SmallActionChip(p.name, p.id == active.id) { selectedId = p.id }
                    }
                    SmallActionChip("🍎 MacBook-Preset", false) {
                        authMode = SshAuthMode.PRIVATE_KEY_TEXT
                        remoteCmd = "~/.pocketcraft/bin/pocketcraft"
                        if (name == "Mein PC / Laptop" || name.startsWith("Host ")) name = "MacBook Studio"
                        diagSummary = "MacBook-Preset gesetzt (SSH-Key + ~/.pocketcraft/bin/pocketcraft)."
                    }
                    SmallActionChip("➕ Neu", false) {
                        val added = SshRenderProfile(id = "ssh_${System.currentTimeMillis()}", name = "Host ${profiles.size + 1}")
                        profiles = profiles + added
                        selectedId = added.id
                    }
                    if (profiles.size > 1) {
                        SmallActionChip("🗑️", false) {
                            val filtered = profiles.filterNot { it.id == active.id }
                            profiles = filtered
                            selectedId = filtered.first().id
                            SshRemoteRenderer.saveProfiles(platform.appDataDir, filtered)
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Profilname", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("Host / IP", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.weight(3f))
                        OutlinedTextField(value = port, onValueChange = { port = it }, label = { Text("Port", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.weight(1f))
                    }
                    OutlinedTextField(value = username, onValueChange = { username = it }, label = { Text("Benutzername", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.fillMaxWidth())

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SshAuthMode.entries.forEach { mode ->
                            SmallActionChip(mode.label, authMode == mode) { authMode = mode }
                        }
                    }

                    when (authMode) {
                        SshAuthMode.PASSWORD -> {
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text("Passwort", fontSize = 11.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        SshAuthMode.PRIVATE_KEY_TEXT -> {
                            SmallActionChip("🔑 SSH-Key erzeugen (RSA-3072)", false) {
                                val result = runCatching { SshRemoteRenderer.generateSshKeyPair("pocketcraft") }
                                result.onSuccess { (priv, pub) ->
                                    privateKeyText = priv
                                    generatedPubKey = pub
                                    diagSummary = "✓ RSA-3072-Key erzeugt. Public Key unten auf dem Mac/PC eintragen."
                                }.onFailure { err ->
                                    diagSummary = "✗ Keygen fehlgeschlagen: ${err.message}"
                                }
                            }
                            generatedPubKey?.let { pub ->
                                Surface(color = Color(0xFF162235), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("Public Key (in ~/.ssh/authorized_keys auf Mac/PC):", color = Color(0xFF4ADE80), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                        Text(
                                            "mkdir -p ~/.ssh && echo '$pub' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys",
                                            color = Color(0xFFE2E8F0),
                                            fontSize = 9.sp,
                                            fontFamily = FontFamily.Monospace,
                                        )
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = privateKeyText,
                                onValueChange = { privateKeyText = it },
                                label = { Text("OpenSSH Private Key", fontSize = 11.sp) },
                                minLines = 3,
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = passphrase,
                                onValueChange = { passphrase = it },
                                label = { Text("Key-Passphrase (optional)", fontSize = 11.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        SshAuthMode.PRIVATE_KEY_FILE -> {
                            OutlinedTextField(
                                value = privateKeyPath,
                                onValueChange = { privateKeyPath = it },
                                label = { Text("Pfad zur Key-Datei (z.B. ~/.ssh/id_ed25519)", fontSize = 11.sp) },
                                singleLine = true,
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = passphrase,
                                onValueChange = { passphrase = it },
                                label = { Text("Key-Passphrase (optional)", fontSize = 11.sp) },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                colors = darkFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    OutlinedTextField(value = remoteWorkDir, onValueChange = { remoteWorkDir = it }, label = { Text("Remote-Arbeitsordner", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = remoteCmd, onValueChange = { remoteCmd = it }, label = { Text("Remote PocketCraft-Befehl", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = remoteSegCmd, onValueChange = { remoteSegCmd = it }, label = { Text("Optional: KI-Segmenter-Befehl (leer = Auto)", fontSize = 11.sp) }, singleLine = true, colors = darkFieldColors(), modifier = Modifier.fillMaxWidth())

                    diagSummary?.let { sum ->
                        Surface(color = Color(0xFF162235), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                Text(sum, color = if (sum.startsWith("✓")) Color(0xFF4ADE80) else Color(0xFFFCA5A5), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                diagDetails?.takeIf { it.isNotBlank() }?.let {
                                    Text(it, color = Color(0xFF94A3B8), fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                                }
                            }
                        }
                    }

                    engine.sshStatusMessage?.let { msg ->
                        Text(msg, color = Color(0xFF80DEEA), fontSize = 11.sp)
                    }
                }

                // Haupt-Aktionen
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    SmallActionChip("💾 Speichern", false) {
                        persistCurrent()
                        diagSummary = "✓ Profil gespeichert."
                    }
                    SmallActionChip(if (busy) "Teste…" else "🔌 Testen", false) {
                        val prof = persistCurrent()
                        busy = true
                        scope.launch {
                            val r = SshRemoteRenderer.testConnection(prof, platform.appDataDir)
                            busy = false
                            diagSummary = r.summary
                            diagDetails = r.details
                        }
                    }
                }
                Button(
                    enabled = !busy && engine.project.videoUri != null && host.isNotBlank() && username.isNotBlank(),
                    onClick = {
                        val prof = persistCurrent()
                        onRemoteExport(prof)
                        onClose()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF), contentColor = Color(0xFF05080F)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("🚀 Jetzt per SSH rendern", fontWeight = FontWeight.ExtraBold)
                }
            }
        }
    }
}
