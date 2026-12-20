package com.example.pocketcraft.engine

import com.example.pocketcraft.model.BackgroundConfig
import com.example.pocketcraft.model.BackgroundFillType
import com.example.pocketcraft.model.BackgroundMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Plattformunabhängiger Compositor für hybriden Hintergrund-Austausch:
 * - Chroma-Keying im YCbCr-Farbraum (Cb/Cr-Abstand, robust gegen Helligkeitsschwankungen!)
 * - Automatischer Despill gegen grüne/blaue Lichtsäume an Haaren und Gitarrenkanten
 * - Masken-Glättung (Soft-Threshold, Box-Feather & temporale EMA-Entflackerung)
 * - Fallback-Segmentierung aus den Bildrändern für CPU-Server ohne Python-KI-Paket
 * - Komposition mit Bild, Video, Vollfarbe oder weichgezeichnetem Original-Hintergrund (Bokeh)
 */
object BackgroundCompositor {

    /**
     * Berechnet die Vordergrund-Deckkraft (`0f` = komplett Key-Hintergrund, `1f` = Motiv behalten)
     * anhand des euklidischen Cb/Cr-Abstands im YCbCr-Farbraum.
     */
    fun computeChromaAlpha(
        r: Int,
        g: Int,
        b: Int,
        keyR: Int,
        keyG: Int,
        keyB: Int,
        similarity: Float,
        smoothness: Float,
    ): Float {
        val cb = -0.168736f * r - 0.331264f * g + 0.5f * b
        val cr = 0.5f * r - 0.418688f * g - 0.081312f * b
        val kCb = -0.168736f * keyR - 0.331264f * keyG + 0.5f * keyB
        val kCr = 0.5f * keyR - 0.418688f * keyG - 0.081312f * keyB

        val dist = sqrt((cb - kCb) * (cb - kCb) + (cr - kCr) * (cr - kCr)) / 255f
        val sim = similarity.coerceIn(0.01f, 0.9f)
        val smooth = smoothness.coerceIn(0.005f, 0.5f)
        return ((dist - sim) / smooth).coerceIn(0f, 1f)
    }

    /**
     * Reduziert Farbstiche (Green-/Bluescreen-Spill) auf Vordergrundpixeln an Motivkanten.
     * Schreibt das bereinigte RGB-Ergebnis (`0..255`) in `outRgb[0..2]`.
     */
    fun despillPixel(
        r: Int,
        g: Int,
        b: Int,
        keyR: Int,
        keyG: Int,
        keyB: Int,
        spillStrength: Float,
        outRgb: IntArray,
    ) {
        val s = spillStrength.coerceIn(0f, 1f)
        if (s <= 0.001f) {
            outRgb[0] = r
            outRgb[1] = g
            outRgb[2] = b
            return
        }
        var rr = r
        var gg = g
        var bb = b
        when {
            keyG >= keyR && keyG >= keyB -> {
                // Greenscreen: überstehenden Grünanteil auf das Mittel aus Rot & Blau absenken
                val avg = (r + b) / 2
                if (g > avg) {
                    gg = (g - (g - avg) * s).roundToInt().coerceIn(0, 255)
                }
            }
            keyB >= keyR && keyB >= keyG -> {
                // Bluescreen: überstehenden Blauanteil dämpfen
                val avg = (r + g) / 2
                if (b > avg) {
                    bb = (b - (b - avg) * s).roundToInt().coerceIn(0, 255)
                }
            }
            else -> {
                // Red-/Magenta-Key
                val avg = (g + b) / 2
                if (r > avg) {
                    rr = (r - (r - avg) * s).roundToInt().coerceIn(0, 255)
                }
            }
        }
        outRgb[0] = rr
        outRgb[1] = gg
        outRgb[2] = bb
    }

    /**
     * Verfeinert eine rohe KI-Konfidenzmaske (`0..1`) mit:
     * 1. Weicher Schwellwert-Rampe (`threshold` / `feather`)
     * 2. Schnellem Box-Blur für natürliche Kanten
     * 3. Optionaler temporaler EMA-Glättung gegen Flimmern zwischen Frames
     */
    fun refineMask(
        rawMask: FloatArray,
        prevMask: FloatArray?,
        width: Int,
        height: Int,
        threshold: Float,
        feather: Float,
        temporalAlpha: Float = 0.78f,
    ): FloatArray {
        val count = width * height
        if (rawMask.size < count || width <= 0 || height <= 0) return rawMask

        val thr = threshold.coerceIn(0.05f, 0.95f)
        val band = (feather.coerceIn(0f, 1f) * 0.45f).coerceAtLeast(0.02f)
        val low = (thr - band * 0.5f).coerceAtLeast(0f)
        val high = (thr + band * 0.5f).coerceAtMost(1f)
        val span = (high - low).coerceAtLeast(0.001f)

        val ramp = FloatArray(count)
        for (i in 0 until count) {
            val t = ((rawMask[i] - low) / span).coerceIn(0f, 1f)
            ramp[i] = t * t * (3f - 2f * t) // smoothstep
        }

        // Leichter 1-Radius-Box-Blur wenn Feather aktiv ist
        val blurred = if (feather > 0.08f && width >= 4 && height >= 4) {
            val radius = if (feather > 0.55f) 2 else 1
            boxBlurMask(ramp, width, height, radius)
        } else {
            ramp
        }

        if (prevMask != null && prevMask.size == count) {
            val curW = temporalAlpha.coerceIn(0.2f, 1f)
            val prevW = 1f - curW
            for (i in 0 until count) {
                blurred[i] = (blurred[i] * curW + prevMask[i] * prevW).coerceIn(0f, 1f)
            }
        }
        return blurred
    }

    private fun boxBlurMask(src: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val dst = FloatArray(src.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var sum = 0f
                var cnt = 0
                val x0 = max(0, x - radius)
                val x1 = min(width - 1, x + radius)
                for (kx in x0..x1) {
                    sum += src[row + kx]
                    cnt++
                }
                tmp[row + x] = sum / cnt
            }
        }
        for (y in 0 until height) {
            val y0 = max(0, y - radius)
            val y1 = min(height - 1, y + radius)
            for (x in 0 until width) {
                var sum = 0f
                var cnt = 0
                for (ky in y0..y1) {
                    sum += tmp[ky * width + x]
                    cnt++
                }
                dst[y * width + x] = sum / cnt
            }
        }
        return dst
    }

    /**
     * Schätzt eine einfache Vordergrundmaske über die Farbverteilung der Bildränder, falls auf einem
     * nackten CPU-Server weder `rembg` noch `mediapipe` installiert ist.
     */
    fun estimateBorderForegroundMask(bgra: ByteArray, width: Int, height: Int): FloatArray {
        val mask = FloatArray(width * height)
        if (width < 4 || height < 4) {
            mask.fill(1f)
            return mask
        }
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var samples = 0
        val step = max(1, min(width, height) / 32)
        for (x in 0 until width step step) {
            val topIdx = x * 4
            val botIdx = ((height - 1) * width + x) * 4
            sumB += (bgra[topIdx].toInt() and 0xFF) + (bgra[botIdx].toInt() and 0xFF)
            sumG += (bgra[topIdx + 1].toInt() and 0xFF) + (bgra[botIdx + 1].toInt() and 0xFF)
            sumR += (bgra[topIdx + 2].toInt() and 0xFF) + (bgra[botIdx + 2].toInt() and 0xFF)
            samples += 2
        }
        for (y in 0 until height step step) {
            val leftIdx = y * width * 4
            val rightIdx = (y * width + width - 1) * 4
            sumB += (bgra[leftIdx].toInt() and 0xFF) + (bgra[rightIdx].toInt() and 0xFF)
            sumG += (bgra[leftIdx + 1].toInt() and 0xFF) + (bgra[rightIdx + 1].toInt() and 0xFF)
            sumR += (bgra[leftIdx + 2].toInt() and 0xFF) + (bgra[rightIdx + 2].toInt() and 0xFF)
            samples += 2
        }
        val bgR = (sumR / samples).toFloat()
        val bgG = (sumG / samples).toFloat()
        val bgB = (sumB / samples).toFloat()

        val cx = width * 0.5f
        val cy = height * 0.54f
        for (y in 0 until height) {
            val dy = (y - cy) / (height * 0.55f)
            for (x in 0 until width) {
                val dx = (x - cx) / (width * 0.48f)
                val radial = sqrt(dx * dx + dy * dy)
                val centerBias = (1f - (radial - 0.55f) / 0.65f).coerceIn(0f, 1f)
                val idx = (y * width + x) * 4
                val b = (bgra[idx].toInt() and 0xFF).toFloat()
                val g = (bgra[idx + 1].toInt() and 0xFF).toFloat()
                val r = (bgra[idx + 2].toInt() and 0xFF).toFloat()
                val dist = sqrt((r - bgR) * (r - bgR) + (g - bgG) * (g - bgG) + (b - bgB) * (b - bgB)) / 441.67f
                val colorScore = ((dist - 0.08f) / 0.22f).coerceIn(0f, 1f)
                mask[y * width + x] = (colorScore * 0.72f + centerBias * 0.38f).coerceIn(0f, 1f)
            }
        }
        return mask
    }

    /**
     * Skaliert eine Maske mit beliebiger Auflösung bilinear auf `(dstW, dstH)`.
     */
    fun resizeMaskBilinear(src: FloatArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): FloatArray {
        if (srcW == dstW && srcH == dstH) return src
        val out = FloatArray(dstW * dstH)
        val xScale = (srcW - 1).coerceAtLeast(1).toFloat() / (dstW - 1).coerceAtLeast(1)
        val yScale = (srcH - 1).coerceAtLeast(1).toFloat() / (dstH - 1).coerceAtLeast(1)
        for (y in 0 until dstH) {
            val fy = y * yScale
            val y0 = fy.toInt().coerceIn(0, srcH - 1)
            val y1 = min(srcH - 1, y0 + 1)
            val dy = fy - y0
            for (x in 0 until dstW) {
                val fx = x * xScale
                val x0 = fx.toInt().coerceIn(0, srcW - 1)
                val x1 = min(srcW - 1, x0 + 1)
                val dx = fx - x0
                val m00 = src[y0 * srcW + x0]
                val m10 = src[y0 * srcW + x1]
                val m01 = src[y1 * srcW + x0]
                val m11 = src[y1 * srcW + x1]
                val top = m00 + (m10 - m00) * dx
                val bot = m01 + (m11 - m01) * dx
                out[y * dstW + x] = top + (bot - top) * dy
            }
        }
        return out
    }

    /**
     * Schneller separabler Box-Blur auf einem BGRA-Puffer (für Hintergrund-Bokeh oder weiche Hintergründe).
     */
    fun blurBgra(src: ByteArray, width: Int, height: Int, radius: Int): ByteArray {
        val r = radius.coerceIn(1, 24)
        val tmp = ByteArray(src.size)
        val dst = ByteArray(src.size)
        // Horizontal
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val x0 = max(0, x - r)
                val x1 = min(width - 1, x + r)
                var sb = 0
                var sg = 0
                var sr = 0
                val cnt = x1 - x0 + 1
                for (kx in x0..x1) {
                    val i = (row + kx) * 4
                    sb += src[i].toInt() and 0xFF
                    sg += src[i + 1].toInt() and 0xFF
                    sr += src[i + 2].toInt() and 0xFF
                }
                val o = (row + x) * 4
                tmp[o] = (sb / cnt).toByte()
                tmp[o + 1] = (sg / cnt).toByte()
                tmp[o + 2] = (sr / cnt).toByte()
                tmp[o + 3] = 0xFF.toByte()
            }
        }
        // Vertikal
        for (y in 0 until height) {
            val y0 = max(0, y - r)
            val y1 = min(height - 1, y + r)
            val cnt = y1 - y0 + 1
            for (x in 0 until width) {
                var sb = 0
                var sg = 0
                var sr = 0
                for (ky in y0..y1) {
                    val i = (ky * width + x) * 4
                    sb += tmp[i].toInt() and 0xFF
                    sg += tmp[i + 1].toInt() and 0xFF
                    sr += tmp[i + 2].toInt() and 0xFF
                }
                val o = (y * width + x) * 4
                dst[o] = (sb / cnt).toByte()
                dst[o + 1] = (sg / cnt).toByte()
                dst[o + 2] = (sr / cnt).toByte()
                dst[o + 3] = 0xFF.toByte()
            }
        }
        return dst
    }

    /**
     * Komponiert ein komplettes BGRA-Frame aus Vordergrund (`fgBgra`) und Hintergrund (`bgBgra`,
     * Vollfarbe oder geblurrtem Original) entsprechend [config].
     * Gibt `(komponiertesBgra, verfeinerteMaskeFürNächstenFrame)` zurück.
     */
    fun compositeBgraFrame(
        fgBgra: ByteArray,
        bgBgra: ByteArray?,
        width: Int,
        height: Int,
        config: BackgroundConfig,
        aiMask: FloatArray? = null,
        prevMask: FloatArray? = null,
    ): Pair<ByteArray, FloatArray?> {
        if (config.mode == BackgroundMode.OFF) return fgBgra to null

        val count = width * height
        val resolvedBg: ByteArray? = when (config.fillType) {
            BackgroundFillType.BLUR_ORIGINAL -> blurBgra(
                fgBgra, width, height, (config.bgBlurPx.coerceAtLeast(10f) * 0.6f).roundToInt().coerceIn(3, 20),
            )
            BackgroundFillType.SOLID_COLOR -> null
            BackgroundFillType.IMAGE, BackgroundFillType.VIDEO -> {
                if (bgBgra != null && bgBgra.size >= count * 4 && config.bgBlurPx > 1.5f) {
                    blurBgra(bgBgra, width, height, (config.bgBlurPx * 0.45f).roundToInt().coerceIn(1, 16))
                } else {
                    bgBgra
                }
            }
        }

        val solidR = ((config.colorArgb ushr 16) and 0xFFL).toInt()
        val solidG = ((config.colorArgb ushr 8) and 0xFFL).toInt()
        val solidB = (config.colorArgb and 0xFFL).toInt()

        val keyR = ((config.chromaColorArgb ushr 16) and 0xFFL).toInt()
        val keyG = ((config.chromaColorArgb ushr 8) and 0xFFL).toInt()
        val keyB = (config.chromaColorArgb and 0xFFL).toInt()

        val out = ByteArray(fgBgra.size)
        val despillBuf = IntArray(3)

        val maskToUse: FloatArray? = when (config.mode) {
            BackgroundMode.AI_STUDIO -> {
                if (aiMask != null) {
                    // MatAnyone liefert bereits eine zeitlich geglättete Soft-Alpha-Matte:
                    // keine harte Schwelle und kein doppeltes Temporal-EMA, damit feine Haare erhalten bleiben.
                    val clamped = FloatArray(count) { i -> aiMask.getOrElse(i) { 0f }.coerceIn(0f, 1f) }
                    if (config.edgeFeather > 0.35f && width >= 4 && height >= 4) {
                        boxBlurMask(clamped, width, height, 1)
                    } else {
                        clamped
                    }
                } else {
                    val base = estimateBorderForegroundMask(fgBgra, width, height)
                    refineMask(base, prevMask, width, height, config.maskThreshold, config.edgeFeather)
                }
            }
            BackgroundMode.AI_SUBJECT, BackgroundMode.AI_PERSON -> {
                val base = aiMask ?: estimateBorderForegroundMask(fgBgra, width, height)
                refineMask(base, prevMask, width, height, config.maskThreshold, config.edgeFeather)
            }
            BackgroundMode.CHROMA_KEY -> null
            BackgroundMode.OFF -> null
        }

        for (p in 0 until count) {
            val i = p * 4
            if (i + 3 >= fgBgra.size) break
            val fb = fgBgra[i].toInt() and 0xFF
            val fg = fgBgra[i + 1].toInt() and 0xFF
            val fr = fgBgra[i + 2].toInt() and 0xFF

            val alpha: Float
            val outR: Int
            val outG: Int
            val outB: Int

            if (maskToUse != null) {
                alpha = maskToUse[p]
                outR = fr
                outG = fg
                outB = fb
            } else {
                alpha = computeChromaAlpha(fr, fg, fb, keyR, keyG, keyB, config.chromaSimilarity, config.chromaSmoothness)
                if (alpha > 0.01f && alpha < 0.99f) {
                    despillPixel(fr, fg, fb, keyR, keyG, keyB, config.chromaSpill, despillBuf)
                    outR = despillBuf[0]
                    outG = despillBuf[1]
                    outB = despillBuf[2]
                } else {
                    outR = fr
                    outG = fg
                    outB = fb
                }
            }

            val br: Int
            val bg: Int
            val bb: Int
            if (resolvedBg != null && i + 3 < resolvedBg.size) {
                bb = resolvedBg[i].toInt() and 0xFF
                bg = resolvedBg[i + 1].toInt() and 0xFF
                br = resolvedBg[i + 2].toInt() and 0xFF
            } else {
                br = solidR
                bg = solidG
                bb = solidB
            }

            val inv = 1f - alpha
            out[i] = (outB * alpha + bb * inv).roundToInt().coerceIn(0, 255).toByte()
            out[i + 1] = (outG * alpha + bg * inv).roundToInt().coerceIn(0, 255).toByte()
            out[i + 2] = (outR * alpha + br * inv).roundToInt().coerceIn(0, 255).toByte()
            out[i + 3] = 0xFF.toByte()
        }

        return out to maskToUse
    }
}
