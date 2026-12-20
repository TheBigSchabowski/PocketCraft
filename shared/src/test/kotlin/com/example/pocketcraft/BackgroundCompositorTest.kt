package com.example.pocketcraft

import com.example.pocketcraft.engine.BackgroundCompositor
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.model.BackgroundConfig
import com.example.pocketcraft.model.BackgroundFillType
import com.example.pocketcraft.model.BackgroundMode
import com.example.pocketcraft.model.StudioMaskPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackgroundCompositorTest {

    @Test
    fun chromaKeyReplacesGreenAndKeepsSubject() {
        val alphaGreen = BackgroundCompositor.computeChromaAlpha(10, 230, 15, 0, 255, 0, 0.25f, 0.1f)
        val alphaSkin = BackgroundCompositor.computeChromaAlpha(210, 150, 120, 0, 255, 0, 0.25f, 0.1f)
        assertTrue(alphaGreen < 0.05f, "Grün sollte transparent sein, war $alphaGreen")
        assertTrue(alphaSkin > 0.95f, "Hautton sollte erhalten bleiben, war $alphaSkin")
    }

    @Test
    fun despillReducesExcessGreen() {
        val out = IntArray(3)
        BackgroundCompositor.despillPixel(100, 220, 100, 0, 255, 0, 1.0f, out)
        assertEquals(100, out[1])
    }

    @Test
    fun compositeReplacesMaskedBackgroundWithSolidColor() {
        val w = 4
        val h = 4
        val fg = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            fg[i * 4] = 0
            fg[i * 4 + 1] = 255.toByte()
            fg[i * 4 + 2] = 0
            fg[i * 4 + 3] = 255.toByte()
        }
        val cfg = BackgroundConfig(
            mode = BackgroundMode.CHROMA_KEY,
            fillType = BackgroundFillType.SOLID_COLOR,
            colorArgb = 0xFF102080L,
            chromaColorArgb = 0xFF00FF00L,
        )
        val (comp, _) = BackgroundCompositor.compositeBgraFrame(fg, null, w, h, cfg)
        val b = comp[0].toInt() and 0xFF
        val g = comp[1].toInt() and 0xFF
        val r = comp[2].toInt() and 0xFF
        assertTrue(b > 110 && r < 30 && g < 50, "Erwartet blaues Ersatzbild, war R=$r G=$g B=$b")
    }

    @Test
    fun pocketScriptBgCommandsWorkAndUndo() {
        val engine = ProjectEngine()
        engine.executeCommand("bg subject image /tmp/reindeer_sky.png")
        assertEquals(BackgroundMode.AI_SUBJECT, engine.project.background.mode)
        assertEquals(BackgroundFillType.IMAGE, engine.project.background.fillType)
        assertEquals("/tmp/reindeer_sky.png", engine.project.background.imagePath)

        engine.executeCommand("bg chroma #00FF00 sim 0,32 spill 0,5")
        assertEquals(BackgroundMode.CHROMA_KEY, engine.project.background.mode)
        assertTrue(engine.project.background.chromaSimilarity > 0.30f)

        engine.undo()
        assertEquals(BackgroundMode.AI_SUBJECT, engine.project.background.mode)
    }

    @Test
    fun pocketScriptStudioCommandsAndPointsWork() {
        val engine = ProjectEngine()
        engine.executeCommand("bg studio maxsize 1080 point +0,45,0,60 point -0,80,0,50")
        assertEquals(BackgroundMode.AI_STUDIO, engine.project.background.mode)
        assertEquals(1080, engine.project.background.studioMaxSize)
        assertEquals(2, engine.project.background.studioPoints.size)
        assertEquals(StudioMaskPoint(0.45f, 0.60f, true), engine.project.background.studioPoints[0])
        assertEquals(StudioMaskPoint(0.80f, 0.50f, false), engine.project.background.studioPoints[1])

        engine.executeCommand("bg points clear")
        assertTrue(engine.project.background.studioPoints.isEmpty())
    }

    @Test
    fun studioModePreservesSoftAlphaMatte() {
        val w = 2
        val h = 1
        // Weißer Vordergrund über schwarzem Hintergrund mit weicher 0.5-Alpha-Matte
        val fg = byteArrayOf(
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
        )
        val bg = byteArrayOf(0, 0, 0, 255.toByte(), 0, 0, 0, 255.toByte())
        val mask = floatArrayOf(0.5f, 0.25f)
        val cfg = BackgroundConfig(mode = BackgroundMode.AI_STUDIO, fillType = BackgroundFillType.IMAGE, edgeFeather = 0.2f)
        val (comp, outMask) = BackgroundCompositor.compositeBgraFrame(fg, bg, w, h, cfg, aiMask = mask)
        val r0 = comp[2].toInt() and 0xFF
        val r1 = comp[6].toInt() and 0xFF
        assertTrue(r0 in 122..134, "Soft-Alpha 0.5 sollte erhalten bleiben (R=$r0)")
        assertTrue(r1 in 58..70, "Soft-Alpha 0.25 sollte erhalten bleiben (R=$r1)")
        assertEquals(0.5f, outMask!![0], 0.01f)
    }
}
