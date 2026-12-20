package com.example.pocketcraft

import com.example.pocketcraft.engine.ColorGrading
import com.example.pocketcraft.engine.CubeLut
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.engine.VideoScopesCalculator
import com.example.pocketcraft.model.BuiltInLut
import com.example.pocketcraft.model.ColorGradeConfig
import com.example.pocketcraft.model.FilterConfig
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ColorGradingTest {

    @Test
    fun parseIdentityCubeLutAndSample() {
        val cubeText = """
            # Test 2x2x2 identity LUT
            TITLE "Identity"
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val lut = CubeLut.parse(cubeText)
        assertEquals(2, lut.size)
        assertEquals("Identity", lut.title)
        val out = FloatArray(3)
        lut.sample(0.25f, 0.5f, 0.75f, out)
        assertTrue(abs(out[0] - 0.25f) < 0.001f)
        assertTrue(abs(out[1] - 0.5f) < 0.001f)
        assertTrue(abs(out[2] - 0.75f) < 0.001f)
    }

    @Test
    fun compileLutReturnsNullWhenNeutralAndModifiesWhenExposurePositive() {
        assertNull(ColorGrading.compileLut(FilterConfig(), ColorGradeConfig(), emptyList(), size = 9))
        val bright = ColorGrading.compileLut(
            FilterConfig(),
            ColorGradeConfig(exposure = 1.0f),
            emptyList(),
            size = 9,
        )
        assertNotNull(bright)
        val rgb = IntArray(3)
        bright.sampleRgbByte(80, 80, 80, rgb)
        assertTrue(rgb[0] > 120, "Erwartet aufgehellten Pixel, war ${rgb[0]}")
    }

    @Test
    fun videoScopesCalculatorDetectsBrightFrame() {
        val w = 8
        val h = 8
        val bgra = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            bgra[i * 4] = 200.toByte()     // B
            bgra[i * 4 + 1] = 200.toByte() // G
            bgra[i * 4 + 2] = 200.toByte() // R
            bgra[i * 4 + 3] = 255.toByte() // A
        }
        val scopes = VideoScopesCalculator.computeFromBgra(bgra, w, h, bins = 16, cols = 8)
        assertTrue(scopes.waveformAvg.all { it > 0.7f })
        assertTrue(scopes.histLuma[12] > 0.5f)
    }

    @Test
    fun pocketScriptGradeAndLutCommandsSupportUndoRedo() {
        val engine = ProjectEngine()
        val msg = engine.executeCommand("grade exposure +0,5 temp +0,3 lift 0,05 0 -0,05")
        assertTrue(!msg.startsWith("⚠"), msg)
        assertTrue(abs(engine.project.colorGrade.exposure - 0.5f) < 0.01f)
        assertTrue(abs(engine.project.colorGrade.temperature - 0.3f) < 0.01f)
        assertTrue(abs(engine.project.colorGrade.liftR - 0.05f) < 0.01f)

        engine.executeCommand("lut kodak2383 80%")
        assertEquals(BuiltInLut.KODAK_2383.id, engine.project.colorGrade.lutId)
        assertTrue(abs(engine.project.colorGrade.lutIntensity - 0.8f) < 0.01f)

        engine.undo()
        assertNull(engine.project.colorGrade.lutId)
        engine.redo()
        assertEquals(BuiltInLut.KODAK_2383.id, engine.project.colorGrade.lutId)

        engine.executeCommand("0-4 grade exposure +1,0")
        assertTrue(engine.project.colorGradeAt(2_000L).exposure > 0.9f)
    }
}
