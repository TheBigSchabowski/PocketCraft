package com.example.pocketcraft.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.opengl.GLUtils
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.example.pocketcraft.model.BackgroundConfig
import com.example.pocketcraft.model.BackgroundFillType
import com.example.pocketcraft.model.BackgroundMode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Media3 OpenGL-ES-Effekt für den hybriden Hintergrund-Austausch beim Android-Export:
 * - `CHROMA_KEY`: läuft zu 100 % auf der GPU (YCbCr-Abstand + Spill-Unterdrückung).
 * - `AI_SUBJECT` / `AI_PERSON`: rendert das aktuelle Frame in ein kompaktes Hilfs-FBO (max. 256 px),
 *   erzeugt über ML Kit die Freistellungsmaske, glättet sie temporal gegen Flimmern und
 *   komponiert in voller Ausgabeauflösung über Bild, Video, Vollfarbe oder Bokeh-Weichzeichner.
 */
@OptIn(UnstableApi::class)
class BackgroundReplaceGlEffect(
    private val context: Context,
    private val config: BackgroundConfig,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return BackgroundReplaceShaderProgram(this.context, config, useHdr)
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = config.mode == BackgroundMode.OFF
}

@OptIn(UnstableApi::class)
private class BackgroundReplaceShaderProgram(
    private val appContext: Context,
    private val config: BackgroundConfig,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, 1) {

    private val passThroughProgram: GlProgram
    private val compositeProgram: GlProgram
    private val segmenter: AndroidBackgroundSegmenter? =
        if (config.mode.usesAiMask()) {
            AndroidBackgroundSegmenter()
        } else {
            null
        }

    private var outW = 1
    private var outH = 1
    private var maskW = 160
    private var maskH = 160

    private var bgTexId = 0
    private var maskTexId = 0
    private var workFboId = 0
    private var workTexId = 0
    private var pixelReadBuf: ByteBuffer? = null
    private var maskByteBuf: ByteBuffer? = null
    private var workBitmap: Bitmap? = null
    private var workArgb: IntArray? = null
    private var prevMask: FloatArray? = null

    private var bgVideoRetriever: MediaMetadataRetriever? = null
    private var bgVideoDurationMs: Long = 0L
    private var lastBgVideoBucket: Long = -1L
    private var staticBgLoaded = false

    init {
        val vertexShader = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """.trimIndent()

        val passFrag = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
            }
        """.trimIndent()

        val compositeFrag = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uBgTex;
            uniform sampler2D uMaskTex;
            uniform int uMode;          // 1 = AI mask, 2 = chroma key
            uniform int uFillType;      // 0 = tex, 1 = solid color, 2 = blur original
            uniform vec3 uSolidColor;
            uniform vec3 uKeyColor;
            uniform float uSimilarity;
            uniform float uSmoothness;
            uniform float uSpill;
            uniform float uBlurStep;
            varying vec2 vTexSamplingCoord;

            vec2 rgbToCbCr(vec3 c) {
                float cb = -0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
                float cr = 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
                return vec2(cb, cr);
            }

            vec3 blurSample(vec2 uv) {
                vec3 sum = vec3(0.0);
                float w = uBlurStep;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-w, -w), 0.0, 1.0)).rgb * 0.0625;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, -w), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(uv + vec2(w, -w), 0.0, 1.0)).rgb * 0.0625;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-w, 0.0), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(uv, 0.0, 1.0)).rgb * 0.25;
                sum += texture2D(uTexSampler, clamp(uv + vec2(w, 0.0), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(uv + vec2(-w, w), 0.0, 1.0)).rgb * 0.0625;
                sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, w), 0.0, 1.0)).rgb * 0.125;
                sum += texture2D(uTexSampler, clamp(uv + vec2(w, w), 0.0, 1.0)).rgb * 0.0625;
                return sum;
            }

            void main() {
                vec4 fg = texture2D(uTexSampler, vTexSamplingCoord);
                vec3 bg;
                if (uFillType == 1) {
                    bg = uSolidColor;
                } else if (uFillType == 2) {
                    bg = blurSample(vTexSamplingCoord);
                } else {
                    bg = texture2D(uBgTex, vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y)).rgb;
                }

                float alpha = 1.0;
                vec3 fgRgb = fg.rgb;
                if (uMode == 1) {
                    alpha = texture2D(uMaskTex, vTexSamplingCoord).r;
                } else if (uMode == 2) {
                    vec2 fgCC = rgbToCbCr(fgRgb);
                    vec2 keyCC = rgbToCbCr(uKeyColor);
                    float dist = length(fgCC - keyCC);
                    alpha = clamp((dist - uSimilarity) / max(uSmoothness, 0.005), 0.0, 1.0);
                    if (alpha > 0.01 && alpha < 0.99 && uSpill > 0.01) {
                        if (uKeyColor.g >= uKeyColor.r && uKeyColor.g >= uKeyColor.b) {
                            float avg = 0.5 * (fgRgb.r + fgRgb.b);
                            if (fgRgb.g > avg) fgRgb.g -= (fgRgb.g - avg) * uSpill;
                        } else if (uKeyColor.b >= uKeyColor.r && uKeyColor.b >= uKeyColor.g) {
                            float avg = 0.5 * (fgRgb.r + fgRgb.g);
                            if (fgRgb.b > avg) fgRgb.b -= (fgRgb.b - avg) * uSpill;
                        } else {
                            float avg = 0.5 * (fgRgb.g + fgRgb.b);
                            if (fgRgb.r > avg) fgRgb.r -= (fgRgb.r - avg) * uSpill;
                        }
                    }
                }
                gl_FragColor = vec4(mix(bg, fgRgb, alpha), fg.a);
            }
        """.trimIndent()

        try {
            passThroughProgram = GlProgram(vertexShader, passFrag)
            passThroughProgram.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
            compositeProgram = GlProgram(vertexShader, compositeFrag)
            compositeProgram.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        outW = inputWidth.coerceAtLeast(1)
        outH = inputHeight.coerceAtLeast(1)

        val maxDim = maxOf(outW, outH)
        val scale = (256f / maxDim.toFloat()).coerceAtMost(1f)
        maskW = (outW * scale).roundToInt().coerceAtLeast(32)
        maskH = (outH * scale).roundToInt().coerceAtLeast(32)

        ensureTexturesAndFbo()
        prepareBackgroundSource()
        return Size(outW, outH)
    }

    private fun ensureTexturesAndFbo() {
        if (bgTexId == 0) {
            val ids = IntArray(3)
            GLES20.glGenTextures(3, ids, 0)
            bgTexId = ids[0]
            maskTexId = ids[1]
            workTexId = ids[2]
            for (tex in ids) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
        }

        if (workFboId == 0) {
            val fbos = IntArray(1)
            GLES20.glGenFramebuffers(1, fbos, 0)
            workFboId = fbos[0]
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, workTexId)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, maskW, maskH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, workFboId)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, workTexId, 0)

        pixelReadBuf = ByteBuffer.allocateDirect(maskW * maskH * 4).order(ByteOrder.nativeOrder())
        maskByteBuf = ByteBuffer.allocateDirect(maskW * maskH).order(ByteOrder.nativeOrder())
        workBitmap = Bitmap.createBitmap(maskW, maskH, Bitmap.Config.ARGB_8888)
        workArgb = IntArray(maskW * maskH)

        // Neutrale Startmaske (alles sichtbar)
        maskByteBuf?.let { buf ->
            buf.clear()
            repeat(maskW * maskH) { buf.put(0xFF.toByte()) }
            buf.flip()
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, maskW, maskH, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
        }
    }

    private fun prepareBackgroundSource() {
        if (config.fillType == BackgroundFillType.IMAGE && !staticBgLoaded) {
            val bmp = decodeBackgroundImage(config.imagePath, outW, outH)
            if (bmp != null) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                bmp.recycle()
                staticBgLoaded = true
            }
        } else if (config.fillType == BackgroundFillType.VIDEO && bgVideoRetriever == null) {
            val raw = config.videoPath
            if (!raw.isNullOrBlank()) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    if (raw.startsWith("content://") || raw.startsWith("file://")) {
                        retriever.setDataSource(appContext, Uri.parse(raw))
                    } else {
                        retriever.setDataSource(raw)
                    }
                    bgVideoDurationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 5_000L
                    bgVideoRetriever = retriever
                }
            }
        }
        if (!staticBgLoaded && config.fillType != BackgroundFillType.VIDEO) {
            val fallback = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            fallback.eraseColor(config.colorArgb.toInt())
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, fallback, 0)
            fallback.recycle()
            staticBgLoaded = true
        }
    }

    private fun updateBackgroundVideoFrame(presentationTimeUs: Long) {
        val retriever = bgVideoRetriever ?: return
        if (bgVideoDurationMs <= 0L) return
        val bgMs = (presentationTimeUs / 1000L) % bgVideoDurationMs
        val bucket = bgMs / 66L // ~15 fps Hintergrund-Aktualisierung spart enorm Zeit beim Export
        if (bucket == lastBgVideoBucket) return
        lastBgVideoBucket = bucket
        val frame = runCatching {
            retriever.getFrameAtTime(bgMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull() ?: return
        val scaled = centerCropBitmap(frame, outW, outH)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, scaled, 0)
        if (scaled !== frame) scaled.recycle()
        frame.recycle()
    }

    private fun updateAiMask(inputTexId: Int) {
        val seg = segmenter ?: return
        val readBuf = pixelReadBuf ?: return
        val bmp = workBitmap ?: return
        val argb = workArgb ?: return
        val maskBuf = maskByteBuf ?: return

        // Aktuelles Ausgabebild merken, in Hilfs-FBO klein rendern
        val prevFbo = IntArray(1)
        val prevViewport = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, workFboId)
        GLES20.glViewport(0, 0, maskW, maskH)
        passThroughProgram.use()
        passThroughProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
        passThroughProgram.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        readBuf.clear()
        GLES20.glReadPixels(0, 0, maskW, maskH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readBuf)
        readBuf.rewind()

        // RGBA (GL bottom-up) -> ARGB Bitmap (top-down)
        for (y in 0 until maskH) {
            val dstRow = (maskH - 1 - y) * maskW
            for (x in 0 until maskW) {
                val r = readBuf.get().toInt() and 0xFF
                val g = readBuf.get().toInt() and 0xFF
                val b = readBuf.get().toInt() and 0xFF
                val a = readBuf.get().toInt() and 0xFF
                argb[dstRow + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmp.setPixels(argb, 0, maskW, 0, 0, maskW, maskH)

        val rawMask = seg.segmentMask(bmp, config.mode)
        if (rawMask != null) {
            val refined = BackgroundCompositor.refineMask(
                rawMask, prevMask, maskW, maskH, config.maskThreshold, config.edgeFeather,
            )
            prevMask = refined
            maskBuf.clear()
            // Zurück auf GL bottom-up drehen
            for (y in maskH - 1 downTo 0) {
                val row = y * maskW
                for (x in 0 until maskW) {
                    val v = (refined[row + x] * 255f).roundToInt().coerceIn(0, 255)
                    maskBuf.put(v.toByte())
                }
            }
            maskBuf.flip()
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, maskW, maskH, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, maskBuf)
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            if (config.fillType == BackgroundFillType.VIDEO) {
                updateBackgroundVideoFrame(presentationTimeUs)
            }
            if (config.mode.usesAiMask()) {
                updateAiMask(inputTexId)
            }

            compositeProgram.use()
            compositeProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            compositeProgram.setSamplerTexIdUniform("uBgTex", bgTexId, 1)
            compositeProgram.setSamplerTexIdUniform("uMaskTex", maskTexId, 2)
            compositeProgram.setIntUniform("uMode", if (config.mode == BackgroundMode.CHROMA_KEY) 2 else 1)
            compositeProgram.setIntUniform(
                "uFillType",
                when (config.fillType) {
                    BackgroundFillType.SOLID_COLOR -> 1
                    BackgroundFillType.BLUR_ORIGINAL -> 2
                    else -> 0
                },
            )
            compositeProgram.setFloatsUniform(
                "uSolidColor",
                floatArrayOf(
                    ((config.colorArgb ushr 16) and 0xFFL) / 255f,
                    ((config.colorArgb ushr 8) and 0xFFL) / 255f,
                    (config.colorArgb and 0xFFL) / 255f,
                ),
            )
            compositeProgram.setFloatsUniform(
                "uKeyColor",
                floatArrayOf(
                    ((config.chromaColorArgb ushr 16) and 0xFFL) / 255f,
                    ((config.chromaColorArgb ushr 8) and 0xFFL) / 255f,
                    (config.chromaColorArgb and 0xFFL) / 255f,
                ),
            )
            compositeProgram.setFloatUniform("uSimilarity", config.chromaSimilarity)
            compositeProgram.setFloatUniform("uSmoothness", config.chromaSmoothness)
            compositeProgram.setFloatUniform("uSpill", config.chromaSpill)
            compositeProgram.setFloatUniform("uBlurStep", (config.bgBlurPx.coerceAtLeast(10f) / 480f).coerceIn(0.004f, 0.035f))
            compositeProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    override fun release() {
        super.release()
        runCatching { passThroughProgram.delete() }
        runCatching { compositeProgram.delete() }
        runCatching { segmenter?.close() }
        runCatching { bgVideoRetriever?.release() }
        workBitmap?.recycle()
        workBitmap = null
        val texIds = intArrayOf(bgTexId, maskTexId, workTexId).filter { it != 0 }.toIntArray()
        if (texIds.isNotEmpty()) GLES20.glDeleteTextures(texIds.size, texIds, 0)
        if (workFboId != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(workFboId), 0)
        bgTexId = 0; maskTexId = 0; workTexId = 0; workFboId = 0
    }

    private fun decodeBackgroundImage(path: String?, targetW: Int, targetH: Int): Bitmap? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val raw = if (path.startsWith("content://") || path.startsWith("file://")) {
                appContext.contentResolver.openInputStream(Uri.parse(path))?.use { BitmapFactory.decodeStream(it) }
            } else {
                File(path).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) }
            } ?: return null
            val cropped = centerCropBitmap(raw, targetW, targetH)
            if (cropped !== raw) raw.recycle()
            cropped
        }.getOrNull()
    }

    private fun centerCropBitmap(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val srcAspect = src.width.toFloat() / src.height.coerceAtLeast(1)
        val dstAspect = targetW.toFloat() / targetH.coerceAtLeast(1)
        val srcRect = if (srcAspect > dstAspect) {
            val cropW = (src.height * dstAspect).roundToInt()
            val x0 = (src.width - cropW) / 2
            Rect(x0, 0, x0 + cropW, src.height)
        } else {
            val cropH = (src.width / dstAspect).roundToInt()
            val y0 = (src.height - cropH) / 2
            Rect(0, y0, src.width, y0 + cropH)
        }
        canvas.drawBitmap(src, srcRect, Rect(0, 0, targetW, targetH), null)
        return out
    }
}
