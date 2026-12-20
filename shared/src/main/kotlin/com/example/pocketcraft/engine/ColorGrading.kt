package com.example.pocketcraft.engine

import com.example.pocketcraft.model.BuiltInLut
import com.example.pocketcraft.model.ColorGradeConfig
import com.example.pocketcraft.model.CustomLutEntry
import com.example.pocketcraft.model.FilterConfig
import com.example.pocketcraft.model.VideoFilterPreset
import java.io.File
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Geparste 3D-LUT im Adobe-/DaVinci-/FilmCraft-`.cube`-Format.
 *
 * Speichert RGB-Triplets als flaches FloatArray im `.cube`-Standardlayout (Rot läuft am schnellsten:
 * Index = `(b * size * size + g * size + r) * 3`). Dadurch können beliebige externe Look-Dateien
 * ohne native Abhängigkeiten auf Android, macOS, Linux und Headless-Servern interpoliert werden.
 */
class CubeLut(
    val size: Int,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val data: FloatArray,
    val title: String = "",
) {
    init {
        require(size >= 2) { "LUT_3D_SIZE muss >= 2 sein (ist $size)." }
        require(data.size == size * size * size * 3) {
            "LUT-Datengröße stimmt nicht: erwartet ${size * size * size * 3}, erhalten ${data.size}."
        }
    }

    /** Trilineare Interpolation eines RGB-Farbwerts (0..1) durch die 3D-LUT. */
    fun sample(r: Float, g: Float, b: Float, out: FloatArray) {
        val nr = ((r - domainMin[0]) / (domainMax[0] - domainMin[0]).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        val ng = ((g - domainMin[1]) / (domainMax[1] - domainMin[1]).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        val nb = ((b - domainMin[2]) / (domainMax[2] - domainMin[2]).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)

        val maxIdx = (size - 1).toFloat()
        val fr = nr * maxIdx
        val fg = ng * maxIdx
        val fb = nb * maxIdx

        val r0 = floor(fr).toInt().coerceIn(0, size - 1)
        val g0 = floor(fg).toInt().coerceIn(0, size - 1)
        val b0 = floor(fb).toInt().coerceIn(0, size - 1)
        val r1 = (r0 + 1).coerceAtMost(size - 1)
        val g1 = (g0 + 1).coerceAtMost(size - 1)
        val b1 = (b0 + 1).coerceAtMost(size - 1)

        val dr = fr - r0
        val dg = fg - g0
        val db = fb - b0

        val s = size
        val s2 = s * s

        for (c in 0 until 3) {
            val c000 = data[(b0 * s2 + g0 * s + r0) * 3 + c]
            val c100 = data[(b0 * s2 + g0 * s + r1) * 3 + c]
            val c010 = data[(b0 * s2 + g1 * s + r0) * 3 + c]
            val c110 = data[(b0 * s2 + g1 * s + r1) * 3 + c]
            val c001 = data[(b1 * s2 + g0 * s + r0) * 3 + c]
            val c101 = data[(b1 * s2 + g0 * s + r1) * 3 + c]
            val c011 = data[(b1 * s2 + g1 * s + r0) * 3 + c]
            val c111 = data[(b1 * s2 + g1 * s + r1) * 3 + c]

            val c00 = c000 + (c100 - c000) * dr
            val c10 = c010 + (c110 - c010) * dr
            val c01 = c001 + (c101 - c001) * dr
            val c11 = c011 + (c111 - c011) * dr

            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg

            out[c] = (c0 + (c1 - c0) * db).coerceIn(0f, 1f)
        }
    }

    companion object {
        /** Parst den Textinhalt einer `.cube`-Datei (inkl. Kommentaren, TITLE, DOMAIN_MIN/MAX). */
        fun parse(text: String): CubeLut {
            var size = -1
            var title = ""
            val domainMin = floatArrayOf(0f, 0f, 0f)
            val domainMax = floatArrayOf(1f, 1f, 1f)
            val values = ArrayList<Float>(33 * 33 * 33 * 3)

            for (rawLine in text.lineSequence()) {
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                val parts = line.split(Regex("\\s+"))
                when (parts[0].uppercase()) {
                    "TITLE" -> title = line.substringAfter(' ', "").trim().trim('"')
                    "LUT_3D_SIZE" -> size = parts.getOrNull(1)?.toIntOrNull()
                        ?: error("Ungültiger LUT_3D_SIZE-Wert: '$line'")
                    "LUT_1D_SIZE" -> error("Nur 3D-.cube-LUTs (LUT_3D_SIZE) werden unterstützt.")
                    "DOMAIN_MIN" -> {
                        if (parts.size >= 4) {
                            domainMin[0] = parts[1].toFloat()
                            domainMin[1] = parts[2].toFloat()
                            domainMin[2] = parts[3].toFloat()
                        }
                    }
                    "DOMAIN_MAX" -> {
                        if (parts.size >= 4) {
                            domainMax[0] = parts[1].toFloat()
                            domainMax[1] = parts[2].toFloat()
                            domainMax[2] = parts[3].toFloat()
                        }
                    }
                    "LUT_3D_INPUT_RANGE" -> {
                        if (parts.size >= 3) {
                            val lo = parts[1].toFloat()
                            val hi = parts[2].toFloat()
                            domainMin.fill(lo)
                            domainMax.fill(hi)
                        }
                    }
                    else -> {
                        if (parts.size >= 3) {
                            val r = parts[0].toFloatOrNull()
                            val g = parts[1].toFloatOrNull()
                            val b = parts[2].toFloatOrNull()
                            if (r != null && g != null && b != null) {
                                values.add(r)
                                values.add(g)
                                values.add(b)
                            }
                        }
                    }
                }
            }

            if (size < 2) error("Keine gültige LUT_3D_SIZE-Angabe in der .cube-Datei gefunden.")
            val expected = size * size * size * 3
            if (values.size != expected) {
                error("Unvollständige .cube-Datei: erwartet $expected Werte für ${size}³ LUT, gefunden ${values.size}.")
            }
            return CubeLut(
                size = size,
                domainMin = domainMin,
                domainMax = domainMax,
                data = values.toFloatArray(),
                title = title,
            )
        }

        /** Lädt eine `.cube`-Datei sicher vom Dateisystem; `null`, falls sie fehlt oder ungültig ist. */
        fun load(file: File): CubeLut? {
            if (!file.isFile) return null
            return runCatching { parse(file.readText()) }.getOrNull()
        }
    }
}

/**
 * Kompiliertes 3D-Lookup-Table-Objekt, das die gesamte Grading-Pipeline (Filter + Exposure +
 * Temperature/Tint + Lift/Gamma/Gain + Shadows/Highlights/Whites/Blacks + Contrast + Saturation/Vibrance
 * + eingebaute/externe LUT) in einen einzigen schnellen Lookup pro Pixel zusammenfasst.
 *
 * Layout: `(b * size * size + g * size + r) * 3` mit Werten in `0..1`.
 */
class CompiledLut3D(val size: Int, val data: FloatArray) {

    /**
     * Erzeugt den 3D-ARGB-Würfel für Android Media3 `SingleColorLut.createFromCube(int[][][])`.
     * Media3 erwartet Indexierung `[r][g][b]` mit gepacktem `0xFFRRGGBB`.
     */
    fun toAndroidArgbCube(): Array<Array<IntArray>> {
        val cube = Array(size) { Array(size) { IntArray(size) } }
        val s2 = size * size
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val idx = (b * s2 + g * size + r) * 3
                    val ri = (data[idx] * 255f).roundToInt().coerceIn(0, 255)
                    val gi = (data[idx + 1] * 255f).roundToInt().coerceIn(0, 255)
                    val bi = (data[idx + 2] * 255f).roundToInt().coerceIn(0, 255)
                    cube[r][g][b] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
            }
        }
        return cube
    }

    /** Schnelle trilineare Interpolation eines 8-Bit-RGB-Pixels (Ergebnis in `outRgb[0..2]` 0..255). */
    fun sampleRgbByte(rByte: Int, gByte: Int, bByte: Int, outRgb: IntArray) {
        val maxIdx = (size - 1).toFloat()
        val scale = maxIdx / 255f
        val fr = rByte * scale
        val fg = gByte * scale
        val fb = bByte * scale

        val r0 = fr.toInt().coerceIn(0, size - 1)
        val g0 = fg.toInt().coerceIn(0, size - 1)
        val b0 = fb.toInt().coerceIn(0, size - 1)
        val r1 = (r0 + 1).coerceAtMost(size - 1)
        val g1 = (g0 + 1).coerceAtMost(size - 1)
        val b1 = (b0 + 1).coerceAtMost(size - 1)

        val dr = fr - r0
        val dg = fg - g0
        val db = fb - b0
        val s = size
        val s2 = s * s

        for (c in 0 until 3) {
            val c000 = data[(b0 * s2 + g0 * s + r0) * 3 + c]
            val c100 = data[(b0 * s2 + g0 * s + r1) * 3 + c]
            val c010 = data[(b0 * s2 + g1 * s + r0) * 3 + c]
            val c110 = data[(b0 * s2 + g1 * s + r1) * 3 + c]
            val c001 = data[(b1 * s2 + g0 * s + r0) * 3 + c]
            val c101 = data[(b1 * s2 + g0 * s + r1) * 3 + c]
            val c011 = data[(b1 * s2 + g1 * s + r0) * 3 + c]
            val c111 = data[(b1 * s2 + g1 * s + r1) * 3 + c]

            val c00 = c000 + (c100 - c000) * dr
            val c10 = c010 + (c110 - c010) * dr
            val c01 = c001 + (c101 - c001) * dr
            val c11 = c011 + (c111 - c011) * dr

            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg

            outRgb[c] = ((c0 + (c1 - c0) * db) * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    /** Wendet die 3D-LUT direkt auf einen BGRA-Pixelpuffer an (Desktop- & Server-Export). */
    fun applyToBgraInPlace(bgra: ByteArray, width: Int, height: Int) {
        val totalBytes = minOf(bgra.size, width * height * 4)
        val outRgb = IntArray(3)
        var i = 0
        while (i + 3 < totalBytes) {
            val b = bgra[i].toInt() and 0xFF
            val g = bgra[i + 1].toInt() and 0xFF
            val r = bgra[i + 2].toInt() and 0xFF
            sampleRgbByte(r, g, b, outRgb)
            bgra[i] = outRgb[2].toByte()
            bgra[i + 1] = outRgb[1].toByte()
            bgra[i + 2] = outRgb[0].toByte()
            i += 4
        }
    }

    /** Wendet die 3D-LUT direkt auf einen gepackten ARGB-Int-Puffer an (Android Live-Preview). */
    fun applyToArgbIntsInPlace(argb: IntArray) {
        val outRgb = IntArray(3)
        for (i in argb.indices) {
            val px = argb[i]
            val a = px and 0xFF000000.toInt()
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            sampleRgbByte(r, g, b, outRgb)
            argb[i] = a or (outRgb[0] shl 16) or (outRgb[1] shl 8) or outRgb[2]
        }
    }
}

/**
 * Zentrale Color-Grading-Engine (inspiriert von FilmCraft).
 *
 * Alle Regler (Belichtung, Kontrast, Lichter, Schatten, Weiß, Schwarz, Temperatur, Tönung,
 * Sättigung, Dynamik/Vibrance, Lift/Gamma/Gain Color Wheels sowie eingebaute & `.cube` 3D-LUTs)
 * werden plattformunabhängig berechnet und über einen LRU-Cache in eine [CompiledLut3D] gebacken.
 */
object ColorGrading {

    private val externalLutCache = object : LinkedHashMap<String, CubeLut?>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CubeLut?>?): Boolean = size > 6
    }

    private val compiledCache = object : LinkedHashMap<String, CompiledLut3D>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompiledLut3D>?): Boolean = size > 8
    }

    /** `true`, wenn weder Filter-Preset noch Color Grading das Bild verändern. */
    fun isNeutral(filter: FilterConfig, grade: ColorGradeConfig): Boolean =
        FilterMath.colorMatrix(filter) == null && grade.isNeutral()

    private fun resolveExternalLut(lutId: String?, customLuts: List<CustomLutEntry>): CubeLut? {
        if (lutId.isNullOrBlank() || lutId == BuiltInLut.NONE.id) return null
        if (BuiltInLut.entries.any { it.id == lutId }) return null
        val entry = customLuts.firstOrNull { it.id == lutId || it.displayName.equals(lutId, ignoreCase = true) }
        val path = entry?.filePath ?: lutId
        val file = File(path)
        if (!file.isFile) return null
        val cacheKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        return synchronized(externalLutCache) {
            if (externalLutCache.containsKey(cacheKey)) {
                externalLutCache[cacheKey]
            } else {
                CubeLut.load(file).also { externalLutCache[cacheKey] = it }
            }
        }
    }

    /**
     * Kompiliert Filter + Color Grade + optionale `.cube` LUT in einen 3D-Würfel (`size` = 17 für
     * schnelle Vorschau oder 33 für Export). Gibt `null` zurück, wenn alles neutral ist.
     */
    fun compileLut(
        filter: FilterConfig,
        grade: ColorGradeConfig,
        customLuts: List<CustomLutEntry> = emptyList(),
        size: Int = 33,
    ): CompiledLut3D? {
        if (isNeutral(filter, grade)) return null
        val extLut = resolveExternalLut(grade.lutId, customLuts)
        val extStamp = if (extLut != null) {
            val path = customLuts.firstOrNull { it.id == grade.lutId }?.filePath ?: grade.lutId
            val f = path?.let(::File)
            "${f?.absolutePath}:${f?.lastModified()}"
        } else {
            "none"
        }
        val key = "$size|$filter|$grade|$extStamp"
        synchronized(compiledCache) {
            compiledCache[key]?.let { return it }
        }

        val data = FloatArray(size * size * size * 3)
        val out = FloatArray(3)
        val denom = (size - 1).coerceAtLeast(1).toFloat()
        val s2 = size * size
        for (bi in 0 until size) {
            val b = bi / denom
            for (gi in 0 until size) {
                val g = gi / denom
                for (ri in 0 until size) {
                    val r = ri / denom
                    gradePixel(r, g, b, filter, grade, extLut, out)
                    val idx = (bi * s2 + gi * size + ri) * 3
                    data[idx] = out[0]
                    data[idx + 1] = out[1]
                    data[idx + 2] = out[2]
                }
            }
        }
        val compiled = CompiledLut3D(size, data)
        synchronized(compiledCache) {
            compiledCache[key] = compiled
        }
        return compiled
    }

    /**
     * Verarbeitet ein einzelnes RGB-Pixel (0..1) durch die vollständige FilmCraft-Grading-Pipeline.
     */
    fun gradePixel(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        filter: FilterConfig,
        grade: ColorGradeConfig,
        externalLut: CubeLut?,
        out: FloatArray,
    ) {
        var r = rIn.coerceIn(0f, 1f)
        var g = gIn.coerceIn(0f, 1f)
        var b = bIn.coerceIn(0f, 1f)

        // 1. Klassisches Filter-Preset + Feinregler (identische Reihenfolge wie FilterMath)
        val filterMat = FilterMath.colorMatrix(filter)
        if (filterMat != null) {
            val nr = (filterMat[0] * r + filterMat[1] * g + filterMat[2] * b + filterMat[4] / 255f)
            val ng = (filterMat[5] * r + filterMat[6] * g + filterMat[7] * b + filterMat[9] / 255f)
            val nb = (filterMat[10] * r + filterMat[11] * g + filterMat[12] * b + filterMat[14] / 255f)
            r = nr.coerceIn(0f, 1f)
            g = ng.coerceIn(0f, 1f)
            b = nb.coerceIn(0f, 1f)
        }

        // 2. Belichtung (Blendenstufen / Stops)
        if (abs(grade.exposure) > 0.001f) {
            val gain = 2f.pow(grade.exposure.coerceIn(-2.5f, 2.5f))
            r *= gain
            g *= gain
            b *= gain
        }

        // 3. Weißabgleich (Temperatur: Warm/Kalt, Tönung: Grün/Magenta)
        if (abs(grade.temperature) > 0.001f || abs(grade.tint) > 0.001f) {
            val temp = grade.temperature.coerceIn(-1f, 1f)
            val tint = grade.tint.coerceIn(-1f, 1f)
            r *= (1f + temp * 0.24f + tint * 0.06f).coerceAtLeast(0.2f)
            g *= (1f - tint * 0.18f).coerceAtLeast(0.2f)
            b *= (1f - temp * 0.24f + tint * 0.06f).coerceAtLeast(0.2f)
        }

        r = r.coerceIn(0f, 1f)
        g = g.coerceIn(0f, 1f)
        b = b.coerceIn(0f, 1f)

        // 4. Lift / Gamma / Gain (3-Wege Color Wheels für Schatten, Mitten und Lichter)
        r = applyWheelChannel(r, grade.liftR, grade.gammaR, grade.gainR)
        g = applyWheelChannel(g, grade.liftG, grade.gammaG, grade.gainG)
        b = applyWheelChannel(b, grade.liftB, grade.gammaB, grade.gainB)

        // 5. Tonwert-Bereiche (Blacks, Shadows, Highlights, Whites) über weiche Luma-Masken
        if (abs(grade.blacks) > 0.001f || abs(grade.shadows) > 0.001f ||
            abs(grade.highlights) > 0.001f || abs(grade.whites) > 0.001f
        ) {
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val blacksMask = (1f - luma / 0.28f).coerceIn(0f, 1f).let { it * it }
            val shadowsMask = (1f - luma / 0.58f).coerceIn(0f, 1f) * (1f - blacksMask * 0.5f)
            val whitesMask = ((luma - 0.72f) / 0.28f).coerceIn(0f, 1f).let { it * it }
            val highlightsMask = ((luma - 0.42f) / 0.58f).coerceIn(0f, 1f) * (1f - whitesMask * 0.5f)

            val delta = grade.blacks * 0.22f * blacksMask +
                grade.shadows * 0.28f * shadowsMask +
                grade.highlights * 0.28f * highlightsMask +
                grade.whites * 0.24f * whitesMask
            r = (r + delta).coerceIn(0f, 1f)
            g = (g + delta).coerceIn(0f, 1f)
            b = (b + delta).coerceIn(0f, 1f)
        }

        // 6. Kontrast (S-Kurve um den Mittelpunkt 0.5)
        if (abs(grade.contrast) > 0.001f) {
            val c = grade.contrast.coerceIn(-1f, 1f)
            val factor = 1f + c * 0.75f
            r = ((r - 0.5f) * factor + 0.5f).coerceIn(0f, 1f)
            g = ((g - 0.5f) * factor + 0.5f).coerceIn(0f, 1f)
            b = ((b - 0.5f) * factor + 0.5f).coerceIn(0f, 1f)
            if (c > 0f) {
                val blend = c * 0.28f
                r = r + (sCurve(r) - r) * blend
                g = g + (sCurve(g) - g) * blend
                b = b + (sCurve(b) - b) * blend
            }
        }

        // 7. Sättigung & Dynamik (Vibrance schützt Hauttöne und hochgesättigte Farben)
        if (abs(grade.saturation) > 0.001f || abs(grade.vibrance) > 0.001f) {
            val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val curSat = if (maxC > 1e-4f) (maxC - minC) / maxC else 0f
            val skinProtect = if (r > g && g > b && (r - b) > 0.08f) 0.55f else 1.0f
            val vibBoost = grade.vibrance * (1f - curSat) * 0.9f * skinProtect
            val satFactor = (1f + grade.saturation + vibBoost).coerceIn(0f, 2.5f)
            r = (luma + (r - luma) * satFactor).coerceIn(0f, 1f)
            g = (luma + (g - luma) * satFactor).coerceIn(0f, 1f)
            b = (luma + (b - luma) * satFactor).coerceIn(0f, 1f)
        }

        // 8. Eingebaute Film-LUT oder externe .cube 3D-LUT (mit Intensitäts-Blend)
        val lutAmount = grade.lutIntensity.coerceIn(0f, 1f)
        val builtIn = grade.lutId?.let { id -> BuiltInLut.entries.firstOrNull { it.id == id } }
        if (lutAmount > 0.001f) {
            if (builtIn != null && builtIn != BuiltInLut.NONE) {
                val lutOut = FloatArray(3)
                applyBuiltInLut(r, g, b, builtIn, lutOut)
                r += (lutOut[0] - r) * lutAmount
                g += (lutOut[1] - g) * lutAmount
                b += (lutOut[2] - b) * lutAmount
            } else if (externalLut != null) {
                val lutOut = FloatArray(3)
                externalLut.sample(r, g, b, lutOut)
                r += (lutOut[0] - r) * lutAmount
                g += (lutOut[1] - g) * lutAmount
                b += (lutOut[2] - b) * lutAmount
            }
        }

        out[0] = r.coerceIn(0f, 1f)
        out[1] = g.coerceIn(0f, 1f)
        out[2] = b.coerceIn(0f, 1f)
    }

    private fun applyWheelChannel(v: Float, lift: Float, gamma: Float, gain: Float): Float {
        var c = (v + lift * 0.45f * (1f - v)) * (1f + gain * 0.75f)
        c = c.coerceIn(0f, 1f)
        val exp = (1f / (1f + gamma * 1.15f).coerceIn(0.30f, 3.0f))
        return c.pow(exp).coerceIn(0f, 1f)
    }

    private fun sCurve(x: Float): Float = x * x * (3f - 2f * x)

    /** Prozedurale Film-LUTs (ohne externe Dateien sofort auf Pixel 9 & Desktop verfügbar). */
    private fun applyBuiltInLut(rIn: Float, gIn: Float, bIn: Float, lut: BuiltInLut, out: FloatArray) {
        var r = rIn
        var g = gIn
        var b = bIn
        when (lut) {
            BuiltInLut.NONE -> Unit
            BuiltInLut.KODAK_2383 -> {
                // Klassischer Printfilm: sanft angehobene Tiefen, warme Lichter, leicht kühle Schatten
                r = sCurve(r) * 0.94f + 0.03f
                g = sCurve(g) * 0.92f + 0.03f
                b = sCurve(b) * 0.90f + 0.05f
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val sh = (1f - luma).coerceIn(0f, 1f)
                r += luma * 0.06f - sh * 0.02f
                g += luma * 0.02f
                b += sh * 0.05f - luma * 0.04f
            }
            BuiltInLut.FUJI_ETERNA -> {
                // Zurückhaltende Kinofarben, weiche Übergänge, dezente Sättigung
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = luma + (r - luma) * 0.84f
                g = luma + (g - luma) * 0.88f
                b = luma + (b - luma) * 0.86f
                r = (r * 0.90f + 0.05f)
                g = (g * 0.92f + 0.05f)
                b = (b * 0.91f + 0.06f)
            }
            BuiltInLut.TEAL_ORANGE_PRO -> {
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val sh = (1f - luma).coerceIn(0f, 1f)
                val hi = luma.coerceIn(0f, 1f)
                r = sCurve(r) + hi * 0.09f - sh * 0.06f
                g = sCurve(g) + sh * 0.02f + hi * 0.01f
                b = sCurve(b) + sh * 0.11f - hi * 0.08f
            }
            BuiltInLut.GOLDEN_HOUR -> {
                r = (r * 1.10f + 0.03f)
                g = (g * 1.02f + 0.01f)
                b = (b * 0.82f)
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = luma + (r - luma) * 1.12f
                g = luma + (g - luma) * 1.08f
                b = luma + (b - luma) * 1.05f
            }
            BuiltInLut.NOIR_TRIX -> {
                val mono = (0.30f * r + 0.59f * g + 0.11f * b).coerceIn(0f, 1f)
                val contrast = sCurve(mono)
                r = contrast * 0.96f + 0.02f
                g = contrast * 0.96f + 0.02f
                b = contrast * 0.98f + 0.02f
            }
            BuiltInLut.NEON_NIGHT -> {
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val sh = (1f - luma).coerceIn(0f, 1f)
                val hi = luma.coerceIn(0f, 1f)
                r = sCurve(r) + hi * 0.08f
                g = sCurve(g) * 0.92f + sh * 0.02f
                b = sCurve(b) + sh * 0.12f + hi * 0.06f
                val l2 = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = l2 + (r - l2) * 1.25f
                g = l2 + (g - l2) * 1.18f
                b = l2 + (b - l2) * 1.32f
            }
            BuiltInLut.CLEAN_LOG_REC709 -> {
                // Schnelle Log-zu-Rec.709-Spreizung für flache Kamera-/Smartphone-Log-Clips
                r = sCurve(((r - 0.08f) / 0.84f).coerceIn(0f, 1f))
                g = sCurve(((g - 0.08f) / 0.84f).coerceIn(0f, 1f))
                b = sCurve(((b - 0.08f) / 0.84f).coerceIn(0f, 1f))
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = luma + (r - luma) * 1.22f
                g = luma + (g - luma) * 1.22f
                b = luma + (b - luma) * 1.22f
            }
        }
        out[0] = r.coerceIn(0f, 1f)
        out[1] = g.coerceIn(0f, 1f)
        out[2] = b.coerceIn(0f, 1f)
    }
}

/**
 * Live-Video-Scopes (RGB-Histogramm, Luma-Histogramm und Luma-Waveform), inspiriert von FilmCraft.
 * Alle Arrays sind auf `0..1` normiert und direkt im Compose-Canvas zeichenbar.
 */
data class VideoScopeData(
    val histR: FloatArray,
    val histG: FloatArray,
    val histB: FloatArray,
    val histLuma: FloatArray,
    val waveformCols: Int,
    val waveformMin: FloatArray,
    val waveformAvg: FloatArray,
    val waveformMax: FloatArray,
)

object VideoScopesCalculator {

    /** Berechnet Histogramme & Waveform aus einem BGRA-Puffer (Desktop/Server). */
    fun computeFromBgra(
        bgra: ByteArray,
        width: Int,
        height: Int,
        bins: Int = 64,
        cols: Int = 64,
    ): VideoScopeData {
        val hR = FloatArray(bins)
        val hG = FloatArray(bins)
        val hB = FloatArray(bins)
        val hL = FloatArray(bins)
        val wMin = FloatArray(cols) { 1f }
        val wMax = FloatArray(cols) { 0f }
        val wSum = FloatArray(cols)
        val wCnt = IntArray(cols)

        val stepX = max(1, width / 96)
        val stepY = max(1, height / 64)
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val idx = (y * width + x) * 4
                if (idx + 3 < bgra.size) {
                    val b = (bgra[idx].toInt() and 0xFF)
                    val g = (bgra[idx + 1].toInt() and 0xFF)
                    val r = (bgra[idx + 2].toInt() and 0xFF)
                    val l = (0.2126f * r + 0.7152f * g + 0.0722f * b).roundToInt().coerceIn(0, 255)
                    hR[(r * bins / 256).coerceIn(0, bins - 1)] += 1f
                    hG[(g * bins / 256).coerceIn(0, bins - 1)] += 1f
                    hB[(b * bins / 256).coerceIn(0, bins - 1)] += 1f
                    hL[(l * bins / 256).coerceIn(0, bins - 1)] += 1f

                    val col = (x * cols / max(1, width)).coerceIn(0, cols - 1)
                    val lf = l / 255f
                    if (lf < wMin[col]) wMin[col] = lf
                    if (lf > wMax[col]) wMax[col] = lf
                    wSum[col] += lf
                    wCnt[col]++
                }
                x += stepX
            }
            y += stepY
        }
        return finalize(hR, hG, hB, hL, cols, wMin, wSum, wMax, wCnt)
    }

    /** Berechnet Histogramme & Waveform aus einem gepackten ARGB-Int-Array (Android). */
    fun computeFromArgbInts(
        argb: IntArray,
        width: Int,
        height: Int,
        bins: Int = 64,
        cols: Int = 64,
    ): VideoScopeData {
        val hR = FloatArray(bins)
        val hG = FloatArray(bins)
        val hB = FloatArray(bins)
        val hL = FloatArray(bins)
        val wMin = FloatArray(cols) { 1f }
        val wMax = FloatArray(cols) { 0f }
        val wSum = FloatArray(cols)
        val wCnt = IntArray(cols)

        val stepX = max(1, width / 96)
        val stepY = max(1, height / 64)
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val idx = y * width + x
                if (idx < argb.size) {
                    val px = argb[idx]
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    val l = (0.2126f * r + 0.7152f * g + 0.0722f * b).roundToInt().coerceIn(0, 255)
                    hR[(r * bins / 256).coerceIn(0, bins - 1)] += 1f
                    hG[(g * bins / 256).coerceIn(0, bins - 1)] += 1f
                    hB[(b * bins / 256).coerceIn(0, bins - 1)] += 1f
                    hL[(l * bins / 256).coerceIn(0, bins - 1)] += 1f

                    val col = (x * cols / max(1, width)).coerceIn(0, cols - 1)
                    val lf = l / 255f
                    if (lf < wMin[col]) wMin[col] = lf
                    if (lf > wMax[col]) wMax[col] = lf
                    wSum[col] += lf
                    wCnt[col]++
                }
                x += stepX
            }
            y += stepY
        }
        return finalize(hR, hG, hB, hL, cols, wMin, wSum, wMax, wCnt)
    }

    private fun finalize(
        hR: FloatArray,
        hG: FloatArray,
        hB: FloatArray,
        hL: FloatArray,
        cols: Int,
        wMin: FloatArray,
        wSum: FloatArray,
        wMax: FloatArray,
        wCnt: IntArray,
    ): VideoScopeData {
        val peak = maxOf(hR.maxOrNull() ?: 1f, hG.maxOrNull() ?: 1f, hB.maxOrNull() ?: 1f, hL.maxOrNull() ?: 1f, 1f)
        for (i in hR.indices) {
            hR[i] = (hR[i] / peak).coerceIn(0f, 1f)
            hG[i] = (hG[i] / peak).coerceIn(0f, 1f)
            hB[i] = (hB[i] / peak).coerceIn(0f, 1f)
            hL[i] = (hL[i] / peak).coerceIn(0f, 1f)
        }
        val wAvg = FloatArray(cols)
        for (c in 0 until cols) {
            if (wCnt[c] > 0) {
                wAvg[c] = (wSum[c] / wCnt[c]).coerceIn(0f, 1f)
            } else {
                wMin[c] = 0f
                wMax[c] = 0f
                wAvg[c] = 0f
            }
        }
        return VideoScopeData(hR, hG, hB, hL, cols, wMin, wAvg, wMax)
    }
}
