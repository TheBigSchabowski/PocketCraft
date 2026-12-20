package com.example.pocketcraft.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.example.pocketcraft.engine.AndroidBackgroundSegmenter
import com.example.pocketcraft.engine.BackgroundCompositor
import com.example.pocketcraft.engine.ColorGrading
import com.example.pocketcraft.engine.FilterMath
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.engine.VideoScopesCalculator
import com.example.pocketcraft.model.BackgroundFillType
import com.example.pocketcraft.model.BackgroundMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hält einen [MediaPlayer] auf einer [TextureView].
 *
 * TextureView statt VideoView, weil eine VideoView (SurfaceView) Compose-Transformationen wie
 * Zoom, Verschieben, Drehen und Blur ignoriert – mit TextureView wirken `zoom 2`, `all move 10%l` usw.
 * auch auf echte Videos.
 */
private class PreviewPlayerController(
    private val context: Context,
    private val uri: Uri,
    private val onPrepared: (durationMs: Long) -> Unit,
    private val onError: (String) -> Unit,
) : TextureView.SurfaceTextureListener, PreviewPlaybackController {

    var player: MediaPlayer? = null
        private set
    override var isPrepared by mutableStateOf(false)
        private set

    override val isPlaying: Boolean
        get() = try {
            player?.isPlaying == true
        } catch (_: Exception) {
            false
        }

    var textureView: TextureView? = null
        private set
    private var activeTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var videoWidth = 0
    private var videoHeight = 0
    private var currentSpeed = 1.0f
    private var currentVolume = 1.0f

    fun attach(view: TextureView) {
        textureView = view
        view.surfaceTextureListener = this
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyFitCenter() }
        val st = view.surfaceTexture
        if (view.isAvailable && st != null) {
            onSurfaceTextureAvailable(st, view.width, view.height)
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        releasePlayer()
        activeTexture = st
        val s = Surface(st)
        surface = s
        try {
            val mp = MediaPlayer()
            mp.setDataSource(context, uri)
            mp.setSurface(s)
            mp.isLooping = false
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoWidth = w
                videoHeight = h
                applyFitCenter()
            }
            mp.setOnPreparedListener {
                isPrepared = true
                onPrepared(it.duration.toLong())
            }
            mp.setOnErrorListener { _, what, extra ->
                isPrepared = false
                onError("Video kann nicht abgespielt werden (Fehler $what/$extra).")
                true
            }
            mp.prepareAsync()
            player = mp
        } catch (e: SecurityException) {
            onError("Kein Zugriff mehr auf das Video. Bitte über 📂 Video neu auswählen.")
        } catch (e: Exception) {
            onError("Video konnte nicht geöffnet werden: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = applyFitCenter()

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        // Compose kann kurzzeitig eine zweite TextureView anlegen; wird die alte zerstört,
        // darf das NICHT den Player der aktuellen View freigeben (sonst bleibt das Bild schwarz).
        if (st !== activeTexture) return true
        activeTexture = null
        releasePlayer()
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    /** Video unverzerrt (mit Rand) in den Vorschau-Rahmen einpassen. */
    private fun applyFitCenter() {
        val view = textureView ?: return
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f || videoWidth <= 0 || videoHeight <= 0) return
        val scale = minOf(vw / videoWidth, vh / videoHeight)
        val sx = videoWidth * scale / vw
        val sy = videoHeight * scale / vh
        view.setTransform(Matrix().apply { setScale(sx, sy, vw / 2f, vh / 2f) })
    }

    override fun seekTo(ms: Long) {
        if (!isPrepared) return
        try {
            player?.seekTo(ms, MediaPlayer.SEEK_CLOSEST)
        } catch (_: Exception) {
        }
    }

    override fun start(speed: Float) {
        val mp = player ?: return
        if (!isPrepared) return
        try {
            mp.start()
            applySpeed(speed)
        } catch (_: Exception) {
        }
    }

    override fun applySpeed(speed: Float) {
        val mp = player ?: return
        if (!isPrepared || !mp.isPlaying || abs(speed - currentSpeed) < 0.01f) return
        try {
            mp.playbackParams = PlaybackParams().setSpeed(speed)
            currentSpeed = speed
        } catch (_: Exception) {
        }
    }

    override fun applyVolume(gain: Float) {
        val mp = player ?: return
        val g = gain.coerceIn(0f, 1f)
        if (!isPrepared || abs(g - currentVolume) < 0.01f) return
        try {
            mp.setVolume(g, g)
            currentVolume = g
        } catch (_: Exception) {
        }
    }

    override fun pause() {
        try {
            if (player?.isPlaying == true) player?.pause()
        } catch (_: Exception) {
        }
    }

    override val positionMs: Long
        get() = try {
            player?.currentPosition?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        }

    fun releasePlayer() {
        isPrepared = false
        currentSpeed = 1.0f
        currentVolume = 1.0f
        try {
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        surface?.release()
        surface = null
    }
}

/**
 * Echte Video-Vorschau auf Android. Die Trim-/Schnitt-Logik steckt in [TrimAwarePlaybackEffects].
 */
@Composable
fun TrimAwareVideoPlayer(
    engine: ProjectEngine,
    videoUri: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val controller = remember(videoUri) {
        PreviewPlayerController(
            context = context.applicationContext,
            uri = Uri.parse(videoUri),
            onPrepared = { dur -> engine.syncRealVideoDuration(dur) },
            onError = { msg ->
                engine.isPlaying = false
                engine.statusBanner = msg
            },
        )
    }

    DisposableEffect(controller) {
        onDispose { controller.releasePlayer() }
    }

    val activeFilter = engine.currentFilter(engine.playheadMs)
    val activeGrade = engine.currentColorGrade(engine.playheadMs)
    val activeBg = engine.project.background
    val filterMatrix = remember(activeFilter, activeGrade) { FilterMath.colorMatrix(activeFilter, activeGrade) }

    var previewOverlayBitmap by remember(videoUri) { mutableStateOf<ImageBitmap?>(null) }
    val segmenter = remember(videoUri) { AndroidBackgroundSegmenter() }

    DisposableEffect(segmenter) {
        onDispose { segmenter.close() }
    }

    // Live-Vorschau für Hintergrund-Austausch (ML Kit / Chroma-Key) & Video-Scopes auf Pixel 9
    LaunchedEffect(controller, activeBg, activeFilter, activeGrade, engine.showVideoScopes, controller.isPrepared) {
        if (!controller.isPrepared) return@LaunchedEffect
        val needBg = activeBg.mode != BackgroundMode.OFF
        val needScopes = engine.showVideoScopes
        if (!needBg && !needScopes) {
            previewOverlayBitmap = null
            return@LaunchedEffect
        }

        val bgPath = activeBg.imagePath
        val loadedBgBgra: Pair<ByteArray, Pair<Int, Int>>? = if (needBg && activeBg.fillType == BackgroundFillType.IMAGE && !bgPath.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                loadPreviewBgBgra(context, bgPath, 320, 320)
            }
        } else {
            null
        }
        val previewLut = if (needBg && !ColorGrading.isNeutral(activeFilter, activeGrade)) {
            withContext(Dispatchers.Default) {
                ColorGrading.compileLut(activeFilter, activeGrade, engine.project.customLuts, size = 17)
            }
        } else {
            null
        }
        var prevMask: FloatArray? = null

        while (isActive) {
            val view = controller.textureView
            if (view != null && view.isAvailable && view.width > 0 && view.height > 0) {
                val maxSide = if (needBg) 288 else 128
                val scale = (maxSide.toFloat() / maxOf(view.width, view.height)).coerceAtMost(1f)
                val sw = (view.width * scale).roundToInt().coerceAtLeast(32)
                val sh = (view.height * scale).roundToInt().coerceAtLeast(32)
                val grabbed = runCatching { view.getBitmap(sw, sh) }.getOrNull()
                if (grabbed != null) {
                    val result = withContext(Dispatchers.Default) {
                        val pixels = IntArray(sw * sh)
                        grabbed.getPixels(pixels, 0, sw, 0, 0, sw, sh)

                        val outOverlay: ImageBitmap? = if (needBg) {
                            val fgBgra = argbIntsToBgra(pixels)
                            val scaledBg = loadedBgBgra?.let { (buf, dim) ->
                                scaleBgraCenterCrop(buf, dim.first, dim.second, sw, sh)
                            }
                            val aiMask = if (activeBg.mode.usesAiMask()) {
                                segmenter.segmentMask(grabbed, activeBg.mode)
                            } else {
                                null
                            }
                            val (composited, nextMask) = BackgroundCompositor.compositeBgraFrame(
                                fgBgra = fgBgra,
                                bgBgra = scaledBg,
                                width = sw,
                                height = sh,
                                config = activeBg,
                                aiMask = aiMask,
                                prevMask = prevMask,
                            )
                            prevMask = nextMask
                            previewLut?.applyToBgraInPlace(composited, sw, sh)
                            val outBmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
                            val outArgb = bgraToArgbInts(composited)
                            outBmp.setPixels(outArgb, 0, sw, 0, 0, sw, sh)
                            if (needScopes) {
                                engine.latestScopes = VideoScopesCalculator.computeFromArgbInts(outArgb, sw, sh)
                            }
                            outBmp.asImageBitmap()
                        } else {
                            if (needScopes) {
                                engine.latestScopes = VideoScopesCalculator.computeFromArgbInts(pixels, sw, sh)
                            }
                            null
                        }
                        grabbed.recycle()
                        outOverlay
                    }
                    if (needBg) previewOverlayBitmap = result
                }
            }
            delay(if (needBg) 110L else 180L)
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            factory = { ctx -> TextureView(ctx).also { controller.attach(it) } },
            update = { view ->
                if (filterMatrix != null) {
                    val paint = Paint().apply {
                        colorFilter = ColorMatrixColorFilter(ColorMatrix(filterMatrix))
                    }
                    view.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
                } else {
                    view.setLayerPaint(null)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        previewOverlayBitmap?.let { bmp ->
            if (activeBg.mode != BackgroundMode.OFF) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Hintergrund-Vorschau",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    TrimAwarePlaybackEffects(engine, controller)
}

private fun argbIntsToBgra(argb: IntArray): ByteArray {
    val out = ByteArray(argb.size * 4)
    for (i in argb.indices) {
        val px = argb[i]
        val o = i * 4
        out[o] = (px and 0xFF).toByte()
        out[o + 1] = ((px ushr 8) and 0xFF).toByte()
        out[o + 2] = ((px ushr 16) and 0xFF).toByte()
        out[o + 3] = ((px ushr 24) and 0xFF).toByte()
    }
    return out
}

private fun bgraToArgbInts(bgra: ByteArray): IntArray {
    val out = IntArray(bgra.size / 4)
    for (i in out.indices) {
        val o = i * 4
        val b = bgra[o].toInt() and 0xFF
        val g = bgra[o + 1].toInt() and 0xFF
        val r = bgra[o + 2].toInt() and 0xFF
        out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    return out
}

private fun loadPreviewBgBgra(context: Context, path: String, maxW: Int, maxH: Int): Pair<ByteArray, Pair<Int, Int>>? {
    return runCatching {
        val raw = if (path.startsWith("content://") || path.startsWith("file://")) {
            context.contentResolver.openInputStream(Uri.parse(path))?.use { BitmapFactory.decodeStream(it) }
        } else {
            File(path).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) }
        } ?: return null
        val scale = minOf(maxW.toFloat() / raw.width.coerceAtLeast(1), maxH.toFloat() / raw.height.coerceAtLeast(1), 1f)
        val w = (raw.width * scale).roundToInt().coerceAtLeast(2)
        val h = (raw.height * scale).roundToInt().coerceAtLeast(2)
        val scaled = Bitmap.createScaledBitmap(raw, w, h, true)
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== raw) scaled.recycle()
        raw.recycle()
        argbIntsToBgra(pixels) to (w to h)
    }.getOrNull()
}

private fun scaleBgraCenterCrop(src: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): ByteArray {
    val out = ByteArray(dstW * dstH * 4)
    val srcAspect = srcW.toFloat() / srcH.coerceAtLeast(1)
    val dstAspect = dstW.toFloat() / dstH.coerceAtLeast(1)
    val cropW: Float
    val cropH: Float
    val offX: Float
    val offY: Float
    if (srcAspect > dstAspect) {
        cropH = srcH.toFloat()
        cropW = cropH * dstAspect
        offX = (srcW - cropW) / 2f
        offY = 0f
    } else {
        cropW = srcW.toFloat()
        cropH = cropW / dstAspect
        offX = 0f
        offY = (srcH - cropH) / 2f
    }
    for (y in 0 until dstH) {
        val sy = (offY + (y.toFloat() / dstH) * cropH).toInt().coerceIn(0, srcH - 1)
        for (x in 0 until dstW) {
            val sx = (offX + (x.toFloat() / dstW) * cropW).toInt().coerceIn(0, srcW - 1)
            val si = (sy * srcW + sx) * 4
            val di = (y * dstW + x) * 4
            out[di] = src[si]
            out[di + 1] = src[si + 1]
            out[di + 2] = src[si + 2]
            out[di + 3] = 0xFF.toByte()
        }
    }
    return out
}
