package com.example.pocketcraft.engine

import android.graphics.Bitmap
import com.example.pocketcraft.model.BackgroundMode
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * On-Device KI-Segmentierung für Google Pixel 9 (und andere Android-Geräte):
 * - [BackgroundMode.AI_SUBJECT]: ML Kit Subject Segmentation (hält Gitarrist UND Gitarre zusammen!)
 * - [BackgroundMode.AI_PERSON]: ML Kit Selfie Segmentation (gebündelt, offline immer verfügbar,
 *   dient außerdem als nahtloser Fallback falls das Subject-Modell gerade noch nicht geladen ist).
 */
class AndroidBackgroundSegmenter : AutoCloseable {

    private val selfieSegmenter: Segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .build()
        Segmentation.getClient(options)
    }

    private val subjectSegmenter: SubjectSegmenter? by lazy {
        runCatching {
            val options = SubjectSegmenterOptions.Builder()
                .enableForegroundConfidenceMask()
                .build()
            SubjectSegmentation.getClient(options)
        }.getOrNull()
    }

    @Volatile
    private var subjectFailCount = 0

    /**
     * Erzeugt eine Konfidenzmaske (`0f` = Hintergrund, `1f` = Motiv) in exakt der Auflösung von [bitmap].
     * Im Modus [BackgroundMode.AI_SUBJECT] werden Subject- und Selfie-Maske per `maxOf` vereint,
     * sodass sowohl beide Gitarristen als auch die Gitarre über den gesamten Clip stabil erhalten bleiben.
     * Muss außerhalb des Main-Threads aufgerufen werden (wartet synchron auf den ML-Kit-Task).
     */
    fun segmentMask(bitmap: Bitmap, mode: BackgroundMode): FloatArray? {
        if (mode == BackgroundMode.OFF || mode == BackgroundMode.CHROMA_KEY) return null
        val input = InputImage.fromBitmap(bitmap, 0)

        var subjectMask: FloatArray? = null
        // AI_STUDIO fällt auf Android nahtlos auf Subject+Selfie-Union zurück (Studio-Matting läuft auf Mac/PC/SSH).
        if ((mode == BackgroundMode.AI_SUBJECT || mode == BackgroundMode.AI_STUDIO) && subjectFailCount < 3) {
            val client = subjectSegmenter
            if (client != null) {
                try {
                    val result = Tasks.await(client.process(input), 2_500L, TimeUnit.MILLISECONDS)
                    val maskBuf = result.foregroundConfidenceMask
                    if (maskBuf != null) {
                        subjectMask = floatBufferToArray(maskBuf, bitmap.width * bitmap.height)
                        subjectFailCount = 0
                    }
                } catch (_: Exception) {
                    // Erst nach 3 aufeinanderfolgenden Fehlern dauerhaft auf Selfie-Fallback umschalten
                    subjectFailCount++
                }
            }
        }

        val selfieMask: FloatArray? = try {
            val mask = Tasks.await(selfieSegmenter.process(input), 2_000L, TimeUnit.MILLISECONDS)
            val buffer = mask.buffer
            buffer.rewind()
            val raw = floatByteBufferToArray(buffer, mask.width * mask.height)
            if (mask.width == bitmap.width && mask.height == bitmap.height) {
                raw
            } else {
                BackgroundCompositor.resizeMaskBilinear(raw, mask.width, mask.height, bitmap.width, bitmap.height)
            }
        } catch (_: Exception) {
            null
        }

        return when {
            subjectMask != null && selfieMask != null -> {
                val merged = FloatArray(subjectMask.size)
                for (i in merged.indices) merged[i] = maxOf(subjectMask[i], selfieMask[i])
                merged
            }
            subjectMask != null -> subjectMask
            else -> selfieMask
        }
    }

    private fun floatBufferToArray(buf: java.nio.FloatBuffer, expectedCount: Int): FloatArray {
        val dup = buf.duplicate()
        dup.rewind()
        val count = minOf(dup.remaining(), expectedCount)
        val out = FloatArray(expectedCount)
        dup.get(out, 0, count)
        return out
    }

    private fun floatByteBufferToArray(buf: ByteBuffer, expectedCount: Int): FloatArray {
        val out = FloatArray(expectedCount)
        var i = 0
        while (i < expectedCount && buf.remaining() >= 4) {
            out[i] = buf.float
            i++
        }
        return out
    }

    override fun close() {
        runCatching { selfieSegmenter.close() }
        runCatching { subjectSegmenter?.close() }
    }
}
