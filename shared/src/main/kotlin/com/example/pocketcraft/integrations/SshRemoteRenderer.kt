package com.example.pocketcraft.integrations

import com.example.pocketcraft.model.VideoProject
import com.example.pocketcraft.platform.PlatformHooks
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

@Serializable
enum class SshAuthMode(val label: String) {
    PASSWORD("Passwort"),
    PRIVATE_KEY_TEXT("SSH-Key (Text)"),
    PRIVATE_KEY_FILE("SSH-Key (Datei)"),
}

/**
 * Gespeichertes SSH-Render-Profil für PC, Laptop oder Hostinger-Server.
 */
@Serializable
data class SshRenderProfile(
    val id: String = "ssh_${System.currentTimeMillis()}",
    val name: String = "Mein PC / Server",
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authMode: SshAuthMode = SshAuthMode.PASSWORD,
    val password: String = "",
    val privateKeyText: String = "",
    val privateKeyPath: String = "",
    val passphrase: String = "",
    val remoteWorkDir: String = "~/pocketcraft-jobs",
    val remotePocketCraftCmd: String = "pocketcraft",
    val remoteSegmenterCmd: String = "",
    val cleanupRemoteFiles: Boolean = true,
)

data class SshDiagnosticResult(
    val success: Boolean,
    val summary: String,
    val details: String,
)

/**
 * Vollständiger SSH2-/SFTP-Remote-Render-Client auf Basis von `com.github.mwiede:jsch`.
 *
 * Ablauf:
 * 1. Quellvideo und alle lokalen Assets (Hintergrundbild/-video, `.cube` LUTs, eigene Fonts)
 *    werden per SFTP in ein Job-Verzeichnis auf dem PC/Laptop/Server hochgeladen.
 * 2. Die Pfade in einer Projekt-Kopie (`project.json`) werden auf die Remote-Pfade umgeschrieben.
 * 3. `pocketcraft --project <remote>/project.json --out <remote>/output.mp4` läuft entfernt
 *    (optional inkl. `POCKETCRAFT_SEGMENTER_CMD` für lokale KI-Freistellung wie `rembg`/GPU).
 * 4. Der Fortschritt (`Export: XX%`) wird live zurückgestreamt und das fertige MP4 heruntergeladen.
 */
object SshRemoteRenderer {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val progressRegex = Regex("""Export:\s*(\d{1,3})%""")

    fun profilesFile(appDataDir: File): File =
        File(File(appDataDir, "integrations").apply { mkdirs() }, "ssh_profiles.json")

    fun loadProfiles(appDataDir: File): List<SshRenderProfile> {
        val file = profilesFile(appDataDir)
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(SshRenderProfile.serializer()), file.readText())
        }.getOrDefault(emptyList())
    }

    fun saveProfiles(appDataDir: File, profiles: List<SshRenderProfile>) {
        val file = profilesFile(appDataDir)
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(ListSerializer(SshRenderProfile.serializer()), profiles))
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    /** Escaped ein Shell-Argument sicher mit Single-Quotes für POSIX-Shells. */
    fun shellQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

    /** Stellt sicher, dass Homebrew-, lokale und PocketCraft-Worker-Binaries in SSH-Exec-Shells im PATH liegen. */
    fun buildRemoteEnvPrefix(): String =
        "export PATH=\"\$HOME/.pocketcraft/bin:\$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH\"; "

    /** Ersetzt ein führendes `~/` durch `$remoteHome/`, damit [shellQuote] die Tilde nicht wörtlich einfriert. */
    fun resolveRemoteCmd(rawCmd: String, remoteHome: String): String {
        val trimmed = rawCmd.trim().ifBlank { "pocketcraft" }
        val home = remoteHome.trimEnd('/')
        return when {
            trimmed == "~" -> home
            trimmed.startsWith("~/") -> "$home/${trimmed.removePrefix("~/")}"
            else -> trimmed
        }
    }

    /**
     * Erzeugt ein neues RSA-3072-SSH-Schlüsselpaar im OpenSSH-Format für die passwortlose
     * Anmeldung (z.B. vom Pixel 9 direkt auf das eigene MacBook oder einen Linux-PC).
     * Nutzt RSA-3072 statt ED25519, da JSch ohne Zusatzbibliotheken nur RSA/ECDSA generieren kann.
     * Gibt `(privateKeyOpenSsh, publicKeyLine)` zurück.
     */
    fun generateSshKeyPair(comment: String = "pocketcraft"): Pair<String, String> {
        val jsch = JSch()
        val kpair = KeyPair.genKeyPair(jsch, KeyPair.RSA, 3072)
        return try {
            val privOut = ByteArrayOutputStream()
            val pubOut = ByteArrayOutputStream()
            kpair.writePrivateKey(privOut)
            kpair.writePublicKey(pubOut, comment)
            privOut.toString(StandardCharsets.UTF_8.name()).trim() to
                pubOut.toString(StandardCharsets.UTF_8.name()).trim()
        } finally {
            kpair.dispose()
        }
    }

    /** Öffnet eine authentifizierte JSch-SSH-Sitzung. */
    private fun openSession(profile: SshRenderProfile, appDataDir: File): Session {
        require(profile.host.isNotBlank()) { "Bitte Host/IP angeben." }
        require(profile.username.isNotBlank()) { "Bitte SSH-Benutzernamen angeben." }

        val jsch = JSch()
        val knownHosts = File(File(appDataDir, "integrations").apply { mkdirs() }, "known_hosts")
        if (knownHosts.isFile) {
            runCatching { jsch.setKnownHosts(knownHosts.absolutePath) }
        }

        when (profile.authMode) {
            SshAuthMode.PRIVATE_KEY_TEXT -> {
                require(profile.privateKeyText.isNotBlank()) { "Bitte SSH Private Key einfügen." }
                val keyBytes = profile.privateKeyText.trim().toByteArray(StandardCharsets.UTF_8)
                val passBytes = profile.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                jsch.addIdentity("pocketcraft_${profile.id}", keyBytes, null, passBytes)
            }
            SshAuthMode.PRIVATE_KEY_FILE -> {
                require(profile.privateKeyPath.isNotBlank()) { "Bitte Pfad zur SSH-Key-Datei angeben." }
                val passBytes = profile.passphrase.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                jsch.addIdentity(profile.privateKeyPath, passBytes)
            }
            SshAuthMode.PASSWORD -> Unit
        }

        val session = jsch.getSession(profile.username.trim(), profile.host.trim(), profile.port.coerceIn(1, 65535))
        if (profile.authMode == SshAuthMode.PASSWORD) {
            session.setPassword(profile.password)
        }
        // Auf Mobilgeräten / wechselnden Heimnetz-PCs ohne vorbefüllte known_hosts automatisch verbinden
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
        session.connect(15_000)
        return session
    }

    /** Testet die SSH-Verbindung und prüft entfernte Werkzeuge (PocketCraft CLI, FFmpeg, Python KI). */
    suspend fun testConnection(
        profile: SshRenderProfile,
        appDataDir: File,
    ): SshDiagnosticResult = withContext(Dispatchers.IO) {
        var session: Session? = null
        try {
            session = openSession(profile, appDataDir)
            val (_, homeOut) = execAndCollect(session, "printf '%s' \"\$HOME\"") {}
            val remoteHome = homeOut.trim().ifEmpty { "/tmp" }
            val cmdToken = resolveRemoteCmd(profile.remotePocketCraftCmd, remoteHome)
            val envPrefix = buildRemoteEnvPrefix()
            val matProbe = """
                MAT_PY=""; [ -x "${'$'}HOME/.pocketcraft/matanyone_venv/bin/python" ] && MAT_PY="${'$'}HOME/.pocketcraft/matanyone_venv/bin/python" || MAT_PY="$(command -v python3 2>/dev/null || true)"; if [ -n "${'$'}MAT_PY" ]; then "${'$'}MAT_PY" -c "import matanyone, torch; dev='MPS' if torch.backends.mps.is_available() else ('CUDA' if torch.cuda.is_available() else 'CPU'); print('MAT=' + dev)" 2>/dev/null || echo MAT=MISSING; else echo MAT=MISSING; fi
            """.trimIndent()
            val probe = envPrefix + listOf(
                "echo OS=\$(uname -sr)",
                "echo HOME_DIR=\$HOME",
                "command -v ${shellQuote(cmdToken)} >/dev/null 2>&1 && echo PC=OK || echo PC=MISSING",
                "command -v ffmpeg >/dev/null 2>&1 && echo FFMPEG=OK || echo FFMPEG=MISSING",
                "command -v python3 >/dev/null 2>&1 && python3 -c 'import rembg; print(\"REMBG=OK\")' 2>/dev/null || echo REMBG=MISSING",
                "command -v python3 >/dev/null 2>&1 && python3 -c 'import mediapipe; print(\"MP=OK\")' 2>/dev/null || echo MP=MISSING",
                matProbe,
            ).joinToString("; ")
            val (exit, output) = execAndCollect(session, probe) {}
            val os = Regex("OS=(.*)").find(output)?.groupValues?.get(1)?.trim() ?: "Unbekannt"
            val pcOk = output.contains("PC=OK")
            val ffOk = output.contains("FFMPEG=OK")
            val aiOk = output.contains("REMBG=OK") || output.contains("MP=OK")
            val matDevice = Regex("MAT=(MPS|CUDA|CPU)").find(output)?.groupValues?.get(1)
            val summary = buildString {
                append("✓ Verbunden ($os)")
                append(" · PocketCraft: ${if (pcOk) "OK" else "fehlt"}")
                append(" · FFmpeg: ${if (ffOk) "OK" else "fehlt"}")
                if (matDevice != null) {
                    append(" · Studio: MatAnyone ($matDevice)")
                } else {
                    append(" · KI: ${if (aiOk) "OK" else "CPU-Fallback"}")
                }
            }
            SshDiagnosticResult(
                success = exit == 0,
                summary = summary,
                details = output.trim(),
            )
        } catch (e: Exception) {
            SshDiagnosticResult(
                success = false,
                summary = "✗ SSH-Fehler: ${e.message ?: e.javaClass.simpleName}",
                details = e.stackTraceToString().take(400),
            )
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    /**
     * Lädt Projekt + Assets hoch, rendert auf dem konfigurierten SSH-Rechner und lädt das fertige MP4 herunter.
     */
    suspend fun renderRemotely(
        profile: SshRenderProfile,
        project: VideoProject,
        platform: PlatformHooks,
        outputFile: File,
        onStatus: (String) -> Unit,
        onProgress: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val sourceUri = project.videoUri
            ?: return@withContext Result.failure(IllegalStateException("Bitte zuerst ein Video laden."))

        var session: Session? = null
        var sftp: ChannelSftp? = null
        var remoteJobDir: String? = null
        try {
            onStatus("Bereite Video & Assets für Upload vor…")
            val localVideo = platform.materializeUriToFile(sourceUri, "source.mp4")
                ?: return@withContext Result.failure(IllegalStateException("Quellvideo konnte nicht lokal gelesen werden."))

            onStatus("Verbinde via SSH mit ${profile.host}…")
            session = openSession(profile, platform.appDataDir)
            val (_, homeOut) = execAndCollect(session, "printf '%s' \"\$HOME\"") {}
            val remoteHome = homeOut.trim().ifEmpty { "/tmp" }
            val resolvedWorkDir = if (profile.remoteWorkDir.startsWith("~")) {
                remoteHome + profile.remoteWorkDir.removePrefix("~")
            } else {
                profile.remoteWorkDir.trim().ifEmpty { "$remoteHome/pocketcraft-jobs" }
            }
            val jobDir = "${resolvedWorkDir.trimEnd('/')}/job_${System.currentTimeMillis()}"
            remoteJobDir = jobDir

            execAndCollect(session, "mkdir -p ${shellQuote(jobDir)}") {}
            sftp = (session.openChannel("sftp") as ChannelSftp).apply { connect(15_000) }

            // 1. Quellvideo hochladen
            val remoteVideoPath = "$jobDir/${localVideo.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
            uploadFile(sftp, localVideo, remoteVideoPath, "Video") { pct ->
                onStatus("Lade Video hoch ($pct%)…")
                onProgress((pct * 0.25f).toInt())
            }

            // 2. Optionale Hintergrund-Assets, LUTs & Fonts hochladen und Pfade umschreiben
            var remoteBgImage = project.background.imagePath
            project.background.imagePath?.takeIf { it.isNotBlank() }?.let { raw ->
                platform.materializeUriToFile(raw, "bg_image.png")?.let { f ->
                    val dst = "$jobDir/bg_${f.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
                    uploadFile(sftp, f, dst, "Hintergrundbild") { pct ->
                        onStatus("Lade Hintergrundbild hoch ($pct%)…")
                    }
                    remoteBgImage = dst
                }
            }

            var remoteBgVideo = project.background.videoPath
            project.background.videoPath?.takeIf { it.isNotBlank() }?.let { raw ->
                platform.materializeUriToFile(raw, "bg_video.mp4")?.let { f ->
                    val dst = "$jobDir/bgv_${f.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
                    uploadFile(sftp, f, dst, "Hintergrundvideo") { pct ->
                        onStatus("Lade Hintergrundvideo hoch ($pct%)…")
                    }
                    remoteBgVideo = dst
                }
            }

            val remoteLuts = project.customLuts.map { lut ->
                val f = platform.materializeUriToFile(lut.filePath, "${lut.id}.cube")
                if (f != null) {
                    val dst = "$jobDir/lut_${f.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
                    uploadFile(sftp, f, dst, "LUT ${lut.displayName}") {}
                    lut.copy(filePath = dst)
                } else {
                    lut
                }
            }

            val remoteFonts = project.customFonts.map { font ->
                val f = platform.materializeUriToFile(font.filePath, "${font.id}.ttf")
                if (f != null) {
                    val dst = "$jobDir/font_${f.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
                    uploadFile(sftp, f, dst, "Font ${font.displayName}") {}
                    font.copy(filePath = dst)
                } else {
                    font
                }
            }

            val remoteProject = project.copy(
                videoUri = remoteVideoPath,
                background = project.background.copy(
                    imagePath = remoteBgImage,
                    videoPath = remoteBgVideo,
                ),
                customLuts = remoteLuts,
                customFonts = remoteFonts,
            )

            // 3. project.json hochladen
            val localProjectFile = File(File(platform.appDataDir, "ssh_tmp").apply { mkdirs() }, "project_${System.currentTimeMillis()}.json")
            localProjectFile.writeText(json.encodeToString(VideoProject.serializer(), remoteProject))
            val remoteProjectPath = "$jobDir/project.json"
            val remoteOutputPath = "$jobDir/output.mp4"
            uploadFile(sftp, localProjectFile, remoteProjectPath, "Projekt") {}
            localProjectFile.delete()

            // 4. Remote-Render über PocketCraft-CLI starten
            val segEnv = profile.remoteSegmenterCmd.trim().takeIf { it.isNotEmpty() }
                ?.let { "POCKETCRAFT_SEGMENTER_CMD=${shellQuote(it)} " } ?: ""
            val cliCmd = shellQuote(resolveRemoteCmd(profile.remotePocketCraftCmd, remoteHome))
            val renderCommand = "${buildRemoteEnvPrefix()}$segEnv$cliCmd --project ${shellQuote(remoteProjectPath)} --out ${shellQuote(remoteOutputPath)}"

            onStatus("Rendere auf ${profile.name}…")
            onProgress(28)
            val (exitCode, fullLog) = execAndCollect(session, renderCommand) { line ->
                val match = progressRegex.find(line)
                if (match != null) {
                    val rPct = match.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: 0
                    onProgress(28 + (rPct * 0.62f).toInt())
                    onStatus("Remote-Export: $rPct% (${profile.name})")
                } else if (line.isNotBlank()) {
                    onStatus(line.take(90))
                }
            }

            if (exitCode != 0) {
                return@withContext Result.failure(
                    IllegalStateException("Remote-Render fehlgeschlagen (Exit $exitCode): ${fullLog.takeLast(320)}"),
                )
            }

            // 5. Fertiges Video herunterladen
            onStatus("Lade fertiges Video herunter…")
            outputFile.parentFile?.mkdirs()
            val monitor = object : SftpProgressMonitor {
                private var total = 1L
                private var transferred = 0L
                override fun init(op: Int, src: String?, dest: String?, max: Long) {
                    total = max.coerceAtLeast(1L)
                }
                override fun count(count: Long): Boolean {
                    transferred += count
                    val dlPct = ((transferred * 100L) / total).toInt().coerceIn(0, 100)
                    onProgress(90 + (dlPct * 0.1f).toInt())
                    onStatus("Lade Ergebnis herunter ($dlPct%)…")
                    return true
                }
                override fun end() = Unit
            }
            sftp.get(remoteOutputPath, outputFile.absolutePath, monitor)
            onProgress(100)
            onStatus("✓ Remote-Render fertig!")
            Result.success(outputFile)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            if (profile.cleanupRemoteFiles && session != null && remoteJobDir != null) {
                runCatching { execAndCollect(session, "rm -rf ${shellQuote(remoteJobDir)}") {} }
            }
            runCatching { sftp?.disconnect() }
            runCatching { session?.disconnect() }
        }
    }

    private fun uploadFile(
        sftp: ChannelSftp,
        localFile: File,
        remotePath: String,
        label: String,
        onPercent: (Int) -> Unit,
    ) {
        val total = localFile.length().coerceAtLeast(1L)
        var sent = 0L
        var lastPct = -5
        val monitor = object : SftpProgressMonitor {
            override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit
            override fun count(count: Long): Boolean {
                sent += count
                val pct = ((sent * 100L) / total).toInt().coerceIn(0, 100)
                if (pct >= lastPct + 5 || pct == 100) {
                    lastPct = pct
                    onPercent(pct)
                }
                return true
            }
            override fun end() = Unit
        }
        sftp.put(localFile.absolutePath, remotePath, monitor, ChannelSftp.OVERWRITE)
    }

    private fun execAndCollect(
        session: Session,
        command: String,
        onLine: (String) -> Unit,
    ): Pair<Int, String> {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        channel.inputStream = null
        val stdout = BufferedReader(InputStreamReader(channel.inputStream, StandardCharsets.UTF_8))
        val stderr = BufferedReader(InputStreamReader(channel.errStream, StandardCharsets.UTF_8))
        val outBuf = StringBuilder()
        channel.connect(15_000)

        val errThread = Thread {
            runCatching {
                var line: String?
                while (stderr.readLine().also { line = it } != null) {
                    val l = line.orEmpty()
                    synchronized(outBuf) { outBuf.appendLine(l) }
                    onLine(l)
                }
            }
        }.apply { isDaemon = true; start() }

        var line: String?
        while (stdout.readLine().also { line = it } != null) {
            val l = line.orEmpty()
            synchronized(outBuf) { outBuf.appendLine(l) }
            onLine(l)
        }
        errThread.join(5_000)
        while (!channel.isClosed) {
            Thread.sleep(50L)
        }
        val code = channel.exitStatus
        channel.disconnect()
        return code to synchronized(outBuf) { outBuf.toString() }
    }
}
