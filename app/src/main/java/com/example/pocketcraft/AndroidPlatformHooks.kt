package com.example.pocketcraft

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import com.example.pocketcraft.engine.AndroidPdfManual
import com.example.pocketcraft.engine.FontRegistry
import com.example.pocketcraft.engine.PixelAutoCaptioner
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.model.CustomFontEntry
import com.example.pocketcraft.platform.PlatformHooks
import com.example.pocketcraft.ui.TrimAwareVideoPlayer
import java.io.File

/** Android-Umsetzung der plattformabhängigen Funktionen. */
class AndroidPlatformHooks(context: Context) : PlatformHooks {

    private val appContext = context.applicationContext

    override val isMobile: Boolean = true

    override val appDataDir: File
        get() = appContext.filesDir

    override fun openBrowserUrl(url: String): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)

    override fun materializeUriToFile(uriOrPath: String, targetNameHint: String): File? {
        if (!uriOrPath.startsWith("content://") && !uriOrPath.startsWith("file://")) {
            return File(uriOrPath).takeIf { it.isFile }
        }
        if (uriOrPath.startsWith("file://")) {
            val path = Uri.parse(uriOrPath).path ?: return null
            return File(path).takeIf { it.isFile }
        }
        return runCatching {
            val stageDir = File(appContext.cacheDir, "ssh_stage").apply { mkdirs() }
            val safeName = targetNameHint.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "asset.bin" }
            val out = File(stageDir, "${System.currentTimeMillis()}_$safeName")
            appContext.contentResolver.openInputStream(Uri.parse(uriOrPath))?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            out.takeIf { it.length() > 0L }
        }.getOrNull()
    }

    private val clipboard: ClipboardManager?
        get() = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    override fun copyToClipboard(text: String) {
        clipboard?.setPrimaryClip(ClipData.newPlainText("PocketScript", text))
    }

    override fun readClipboardText(): String? =
        clipboard?.primaryClip?.getItemAt(0)?.coerceToText(appContext)?.toString()

    override fun saveManualPdf(): File = AndroidPdfManual.generatePdfFile(appContext)

    override fun startAutoCaptions(engine: ProjectEngine) {
        PixelAutoCaptioner.startLiveRecognitionOrFallback(appContext, engine)
    }

    override fun customFontFamily(entry: CustomFontEntry): FontFamily =
        FontFamily(FontRegistry.resolveAndroidTypeface(entry.id, listOf(entry)))

    @Composable
    override fun VideoPreview(engine: ProjectEngine, videoUri: String, modifier: Modifier) {
        TrimAwareVideoPlayer(engine = engine, videoUri = videoUri, modifier = modifier)
    }
}
