package com.example.pocketcraft

import android.content.Intent
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.example.pocketcraft.engine.FontRegistry
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.engine.ProjectStore
import com.example.pocketcraft.engine.VideoExporter
import com.example.pocketcraft.integrations.HiggsfieldClient
import com.example.pocketcraft.integrations.SshRemoteRenderer
import com.example.pocketcraft.integrations.SshRenderProfile
import java.io.File
import com.example.pocketcraft.ui.PocketCraftApp
import kotlinx.coroutines.launch

/**
 * Einstiegspunkt der PocketCraft Videoschnitt-App auf Android (optimiert für Pixel 9).
 *
 * Hält die [ProjectEngine] über Konfigurationswechsel (Drehen zwischen Hochformat 2/3:1/3
 * und Querformat 3/4:1/4) hinweg am Leben und bindet die System-Dateiwähler für:
 * - Eigene Videos aus der Galerie
 * - Eigene Schriftarten (.ttf / .otf)
 * - Frame-/Video-Export in den Gerätespeicher
 * an.
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** Prozessweite Engine-Instanz, damit bei Rotation und in Tests sofort darauf zugegriffen werden kann. */
        val sharedEngine: ProjectEngine = ProjectEngine()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingOAuthIntent(intent)
        if (sharedEngine.projectStore == null) {
            sharedEngine.projectStore = ProjectStore(File(filesDir, "projects"))
            // Beim ersten Start des Prozesses das zuletzt geöffnete Projekt wiederherstellen
            if (sharedEngine.currentProjectId == null && !sharedEngine.canUndo) {
                sharedEngine.restoreLastSession()
            }
        }
        val darkBars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = darkBars, navigationBarStyle = darkBars)

        setContent {
            val context = LocalContext.current
            val platform = remember { AndroidPlatformHooks(context) }
            val scope = rememberCoroutineScope()

            // Dateiwähler für echtes Video vom Pixel 9
            // OpenDocument + dauerhafte Leseberechtigung, damit gespeicherte Projekte ihr Video
            // auch nach einem Neustart der App noch öffnen können.
            val videoPicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri: Uri? ->
                if (uri != null) {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: SecurityException) {
                    }
                    val duration = resolveVideoDurationMs(uri) ?: 15_000L
                    val name = resolveDisplayName(uri) ?: "Pixel 9 Clip"
                    sharedEngine.setVideoSource(uri.toString(), duration, name)
                    sharedEngine.statusBanner = "Video geladen: $name (${ProjectEngine.formatSec(duration)})"
                }
            }

            // Dateiwähler für eigene Schriftarten (.ttf / .otf)
            val fontPicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri: Uri? ->
                if (uri != null) {
                    val rawName = resolveDisplayName(uri) ?: "CustomFont.ttf"
                    val cleanTitle = rawName.substringBeforeLast(".")
                    val copied = FontRegistry.importFontFromUri(context, uri, rawName)
                    if (copied != null) {
                        val entry = sharedEngine.registerCustomFont(cleanTitle, copied.absolutePath)
                        sharedEngine.statusBanner = "Schriftart '${entry.displayName}' hinzugefügt & aktiviert!"
                    } else {
                        sharedEngine.statusBanner = "Schriftdatei konnte nicht gelesen werden (.ttf / .otf erwartet)."
                    }
                }
            }

            // Dateiwähler für Hintergrundbild (kopiert dauerhaft nach filesDir/assets/)
            val bgImagePicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri: Uri? ->
                if (uri != null) {
                    val rawName = resolveDisplayName(uri) ?: "background.png"
                    val copied = copyUriToAssets(uri, rawName, "bg_img")
                    if (copied != null) {
                        sharedEngine.setBackgroundImage(copied.absolutePath)
                        sharedEngine.statusBanner = "✓ Hintergrundbild gesetzt: $rawName"
                    } else {
                        sharedEngine.statusBanner = "Hintergrundbild konnte nicht gelesen werden."
                    }
                }
            }

            // Dateiwähler für Hintergrundvideo (dauerhafte Leseberechtigung)
            val bgVideoPicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri: Uri? ->
                if (uri != null) {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: SecurityException) {
                    }
                    val rawName = resolveDisplayName(uri) ?: "background.mp4"
                    sharedEngine.setBackgroundVideo(uri.toString())
                    sharedEngine.statusBanner = "✓ Hintergrundvideo gesetzt: $rawName"
                }
            }

            // Dateiwähler für eigene .cube 3D-LUTs
            val lutPicker = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri: Uri? ->
                if (uri != null) {
                    val rawName = resolveDisplayName(uri) ?: "custom.cube"
                    val copied = copyUriToAssets(uri, rawName, "lut")
                    if (copied != null) {
                        val entry = sharedEngine.registerCustomLut(rawName.substringBeforeLast('.'), copied.absolutePath)
                        sharedEngine.statusBanner = "✓ 3D-LUT '${entry.displayName}' geladen!"
                    } else {
                        sharedEngine.statusBanner = ".cube LUT konnte nicht gelesen werden."
                    }
                }
            }

            val remoteExportAction: (SshRenderProfile) -> Unit = remoteAction@{ profile ->
                if (sharedEngine.exportProgress != null) {
                    sharedEngine.statusBanner = "Export läuft bereits (${sharedEngine.exportProgress}%)…"
                    return@remoteAction
                }
                if (sharedEngine.project.videoUri == null) {
                    sharedEngine.statusBanner = "Lade zuerst ein Video über 📂 Video."
                    return@remoteAction
                }
                sharedEngine.isPlaying = false
                sharedEngine.autosave()
                sharedEngine.exportProgress = 0
                sharedEngine.sshStatusMessage = "Starte SSH-Upload zu ${profile.host}…"
                sharedEngine.statusBanner = "SSH Remote-Render läuft (${profile.name})…"
                scope.launch {
                    val outTmp = File(cacheDir, "ssh_result_${System.currentTimeMillis()}.mp4")
                    val res = try {
                        SshRemoteRenderer.renderRemotely(
                            profile = profile,
                            project = sharedEngine.project,
                            platform = platform,
                            outputFile = outTmp,
                            onStatus = { msg ->
                                sharedEngine.sshStatusMessage = msg
                                sharedEngine.statusBanner = msg
                            },
                            onProgress = { pct -> sharedEngine.exportProgress = pct },
                        )
                    } finally {
                        sharedEngine.exportProgress = null
                    }
                    res.onSuccess { mp4 ->
                        when (val pub = VideoExporter.publishExistingFileToGallery(context, mp4, sharedEngine.project.title)) {
                            is VideoExporter.Outcome.Success -> {
                                sharedEngine.statusBanner = "✓ SSH-Render in Google Fotos gespeichert (${pub.displayPath})"
                                pub.uri?.let { uri ->
                                    sharedEngine.bannerAction = ProjectEngine.BannerAction("▶ In Fotos ansehen") {
                                        openExportedVideo(uri)
                                    }
                                }
                            }
                            is VideoExporter.Outcome.Failure -> sharedEngine.statusBanner = pub.message
                        }
                        mp4.delete()
                    }.onFailure { err ->
                        sharedEngine.sshStatusMessage = "⚠ ${err.message}"
                        sharedEngine.statusBanner = "⚠ SSH-Render fehlgeschlagen: ${err.message}"
                    }
                }
            }

            val exportAction: () -> Unit = exportAction@{
                if (sharedEngine.exportProgress != null) {
                    sharedEngine.statusBanner = "Export läuft bereits (${sharedEngine.exportProgress}%)…"
                    return@exportAction
                }
                if (sharedEngine.project.videoUri == null) {
                    sharedEngine.statusBanner = "Lade zuerst ein Video über 📂 Video – dann kannst du es exportieren."
                    return@exportAction
                }
                sharedEngine.isPlaying = false
                sharedEngine.autosave()
                sharedEngine.exportProgress = 0
                sharedEngine.statusBanner = "Video wird exportiert… (App bitte geöffnet lassen)"
                scope.launch {
                    val outcome = try {
                        VideoExporter.export(context, sharedEngine.project) { pct ->
                            sharedEngine.exportProgress = pct
                        }
                    } finally {
                        sharedEngine.exportProgress = null
                    }
                    when (outcome) {
                        is VideoExporter.Outcome.Success -> {
                            sharedEngine.statusBanner = "✓ Video in Google Fotos gespeichert (${outcome.displayPath})"
                            outcome.uri?.let { uri ->
                                sharedEngine.bannerAction = ProjectEngine.BannerAction("▶ In Fotos ansehen") {
                                    openExportedVideo(uri)
                                }
                            }
                        }
                        is VideoExporter.Outcome.Failure -> sharedEngine.statusBanner = outcome.message
                    }
                }
            }
            sharedEngine.onExportRequested = exportAction

            PocketCraftApp(
                engine = sharedEngine,
                platform = platform,
                onPickVideo = {
                    videoPicker.launch(arrayOf("video/*"))
                },
                onPickCustomFont = {
                    val mimeTypes = arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf")
                    fontPicker.launch(mimeTypes)
                },
                onPickBackgroundImage = {
                    bgImagePicker.launch(arrayOf("image/*"))
                },
                onPickBackgroundVideo = {
                    bgVideoPicker.launch(arrayOf("video/*"))
                },
                onPickLutFile = {
                    lutPicker.launch(arrayOf("*/*"))
                },
                onExportVideo = exportAction,
                onRemoteExport = remoteExportAction,
            )
        }
    }

    /** Öffnet das exportierte Video bevorzugt in Google Fotos (sonst im Standard-Player). */
    private fun openExportedVideo(uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val photos = Intent(view).setPackage("com.google.android.apps.photos")
        try {
            startActivity(photos)
        } catch (_: Exception) {
            try {
                startActivity(view)
            } catch (_: Exception) {
                sharedEngine.statusBanner = "Keine App zum Abspielen gefunden. Das Video liegt in DCIM/Camera."
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingOAuthIntent(intent)
    }

    private fun handleIncomingOAuthIntent(intent: Intent?) {
        val url = intent?.data?.toString() ?: return
        if (url.startsWith("pocketcraft://oauth", ignoreCase = true)) {
            HiggsfieldClient.handleOAuthRedirectUrl(url)
        }
    }

    override fun onStop() {
        super.onStop()
        sharedEngine.isPlaying = false
        sharedEngine.autosave()
    }

    private fun resolveVideoDurationMs(uri: Uri): Long? {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(this, uri)
            val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            retriever.release()
            durStr?.toLongOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun copyUriToAssets(uri: Uri, rawName: String, folder: String): File? = runCatching {
        val dir = File(filesDir, "assets/$folder").apply { mkdirs() }
        val safeName = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val dest = File(dir, "${System.currentTimeMillis()}_$safeName")
        contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        dest.takeIf { it.length() > 0L }
    }.getOrNull()

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
