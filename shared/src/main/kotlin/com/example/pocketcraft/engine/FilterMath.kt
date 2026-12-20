package com.example.pocketcraft.engine

import com.example.pocketcraft.model.ColorGradeConfig
import com.example.pocketcraft.model.FilterConfig
import com.example.pocketcraft.model.VideoFilterPreset
import kotlin.math.abs
import kotlin.math.pow

/**
 * Farbfilter (Preset + Feinjustierung) und schnelles Grading als eine 4x5-Farbmatrix
 * (zeilenweise, Offsets in 0–255), passend für Compose `ColorMatrix`, Skia und Android `TextureView`.
 */
object FilterMath {

    /** `null`, wenn der Filter das Bild nicht verändert. */
    fun colorMatrix(config: FilterConfig): FloatArray? {
        val preset = config.preset
        val intensity = config.intensity.coerceIn(0f, 1f)
        val isNeutral = preset == VideoFilterPreset.NONE &&
            config.brightnessOffset == 0f &&
            config.contrastMultiplier == 1f &&
            config.saturationMultiplier == 1f
        if (isNeutral || intensity <= 0f) return null

        val contrast = 1f + ((preset.contrast * config.contrastMultiplier) - 1f) * intensity
        val saturation = (1f + ((preset.saturation * config.saturationMultiplier) - 1f) * intensity).coerceAtLeast(0f)
        val brightness = ((preset.brightness + config.brightnessOffset) * intensity).coerceIn(-1f, 1f)
        val warmth = preset.warmth * intensity * 35f / 255f
        val sepia = (preset.sepia * intensity).coerceIn(0f, 1f)

        val inv = 1f - saturation
        val r = 0.213f * inv
        val g = 0.715f * inv
        val b = 0.072f * inv
        var m = floatArrayOf(
            r + saturation, g, b, 0f, 0f,
            r, g + saturation, b, 0f, 0f,
            r, g, b + saturation, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
        m = concat(
            floatArrayOf(
                1f + warmth * 2f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, (1f - warmth * 2f).coerceAtLeast(0f), 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
            m,
        )
        if (sepia > 0f) {
            val keep = 1f - sepia
            m = concat(
                floatArrayOf(
                    keep + 0.393f * sepia, 0.769f * sepia, 0.189f * sepia, 0f, 0f,
                    0.349f * sepia, keep + 0.686f * sepia, 0.168f * sepia, 0f, 0f,
                    0.272f * sepia, 0.534f * sepia, keep + 0.131f * sepia, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }
        // Kontrast um die Mitte (127,5) plus Helligkeit
        val offset = (0.5f - 0.5f * contrast + brightness) * 255f
        return concat(
            floatArrayOf(
                contrast, 0f, 0f, 0f, offset,
                0f, contrast, 0f, 0f, offset,
                0f, 0f, contrast, 0f, offset,
                0f, 0f, 0f, 1f, 0f,
            ),
            m,
        )
    }

    /**
     * Erweiterte 4×5-Matrix inkl. FilmCraft-Color-Grading-Näherung (Exposure, Temperatur, Tönung,
     * Contrast, Saturation/Vibrance, Lift/Gain) für 60fps Hardware-Vorschau auf `TextureView`.
     * Der Export nutzt zusätzlich die volle 33³-3D-LUT aus [ColorGrading.compileLut].
     */
    fun colorMatrix(config: FilterConfig, grade: ColorGradeConfig): FloatArray? {
        val base = colorMatrix(config)
        if (grade.isNeutral()) return base

        var m = base ?: floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )

        // Belichtung + Weißabgleich + Gain/Lift als Kanal-Skalierung und Offset
        val expGain = if (abs(grade.exposure) > 0.001f) 2f.pow(grade.exposure.coerceIn(-2.5f, 2.5f)) else 1f
        val temp = grade.temperature.coerceIn(-1f, 1f)
        val tint = grade.tint.coerceIn(-1f, 1f)
        val rScale = expGain * (1f + temp * 0.24f + tint * 0.06f).coerceAtLeast(0.2f) * (1f + grade.gainR * 0.75f)
        val gScale = expGain * (1f - tint * 0.18f).coerceAtLeast(0.2f) * (1f + grade.gainG * 0.75f)
        val bScale = expGain * (1f - temp * 0.24f + tint * 0.06f).coerceAtLeast(0.2f) * (1f + grade.gainB * 0.75f)
        val tonalShift = (grade.shadows * 0.10f + grade.blacks * 0.08f + grade.highlights * 0.06f + grade.whites * 0.06f) * 255f
        val gammaLift = (grade.gammaR + grade.gammaG + grade.gammaB) / 3f * 35f

        m = concat(
            floatArrayOf(
                rScale, 0f, 0f, 0f, (grade.liftR * 0.45f * 255f) + tonalShift + gammaLift + grade.gammaR * 45f,
                0f, gScale, 0f, 0f, (grade.liftG * 0.45f * 255f) + tonalShift + gammaLift + grade.gammaG * 45f,
                0f, 0f, bScale, 0f, (grade.liftB * 0.45f * 255f) + tonalShift + gammaLift + grade.gammaB * 45f,
                0f, 0f, 0f, 1f, 0f,
            ),
            m,
        )

        // Sättigung + genäherte Vibrance
        val sat = (1f + grade.saturation + grade.vibrance * 0.55f).coerceIn(0f, 2.5f)
        if (abs(sat - 1f) > 0.002f) {
            val inv = 1f - sat
            val sr = 0.213f * inv
            val sg = 0.715f * inv
            val sb = 0.072f * inv
            m = concat(
                floatArrayOf(
                    sr + sat, sg, sb, 0f, 0f,
                    sr, sg + sat, sb, 0f, 0f,
                    sr, sg, sb + sat, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }

        // Kontrast um 127,5
        val contrast = (1f + grade.contrast * 0.75f).coerceIn(0.25f, 2.2f)
        if (abs(contrast - 1f) > 0.002f) {
            val offset = (0.5f - 0.5f * contrast) * 255f
            m = concat(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, offset,
                    0f, contrast, 0f, 0f, offset,
                    0f, 0f, contrast, 0f, offset,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }

        return m
    }

    /** Ergebnis wendet erst [first] an, danach [second] (beide 4x5, zeilenweise). */
    private fun concat(second: FloatArray, first: FloatArray): FloatArray {
        val out = FloatArray(20)
        for (row in 0 until 4) {
            for (col in 0 until 5) {
                var sum = 0f
                for (k in 0 until 4) sum += second[row * 5 + k] * first[k * 5 + col]
                if (col == 4) sum += second[row * 5 + 4]
                out[row * 5 + col] = sum
            }
        }
        return out
    }
}
