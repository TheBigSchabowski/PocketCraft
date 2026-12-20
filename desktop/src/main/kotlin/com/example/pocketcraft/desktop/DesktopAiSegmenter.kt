package com.example.pocketcraft.desktop

import com.example.pocketcraft.model.BackgroundMode
import com.example.pocketcraft.model.StudioMaskPoint
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Optionaler lokaler KI-Segmenter für Desktop & Headless-Server (Mac Apple Silicon, PC, Hostinger).
 *
 * Erkennt automatisch:
 * 1. `POCKETCRAFT_SEGMENTER_CMD` (benutzerdefinierter Befehl),
 * 2. Für [BackgroundMode.AI_STUDIO]: SAM 2.1 + MatAnyone über `POCKETCRAFT_MATANYONE_PYTHON`,
 *    `~/.pocketcraft/matanyone_venv/bin/python` oder `python3` (mit MPS/CUDA/CPU-Autodetect),
 * 3. `python3` mit installiertem `rembg` (schneller Motiv-Fallback),
 * 4. `python3` mit installiertem `mediapipe` (schneller Selfie-Fallback).
 *
 * Das Modell wird in einem persistenten Worker-Prozess nur **einmal** für das gesamte Video geladen.
 * Falls kein Python-KI-Paket installiert ist, gibt [segmentBgra] einfach `null` zurück, sodass
 * [com.example.pocketcraft.engine.BackgroundCompositor] nahtlos seinen eingebauten CPU-Fallback nutzt.
 */
class DesktopAiSegmenter(
    private val mode: BackgroundMode = BackgroundMode.AI_SUBJECT,
    private val studioPoints: List<StudioMaskPoint> = emptyList(),
    private val studioMaxSize: Int = 720,
) : AutoCloseable {

    private var process: Process? = null
    private var stdin: DataOutputStream? = null
    private var stdout: DataInputStream? = null
    private var initialized = false
    private var unavailable = false

    companion object {
        private val json = Json { encodeDefaults = true }

        @Volatile
        private var cachedFastBackend: String? = null

        @Volatile
        private var fastBackendChecked = false

        @Volatile
        private var cachedMatAnyonePython: String? = null

        @Volatile
        private var matAnyoneChecked = false

        /** Sucht den Python-Interpreter für Studio-Matting (`matanyone`, `torch`, `ultralytics`). */
        fun detectMatAnyonePython(): String? {
            if (matAnyoneChecked) return cachedMatAnyonePython
            synchronized(this) {
                if (matAnyoneChecked) return cachedMatAnyonePython
                val candidates = buildList {
                    System.getenv("POCKETCRAFT_MATANYONE_PYTHON")?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                    val home = System.getProperty("user.home").orEmpty()
                    if (home.isNotEmpty()) {
                        val venvPy = File(home, ".pocketcraft/matanyone_venv/bin/python")
                        if (venvPy.isFile) add(venvPy.absolutePath)
                    }
                    add("python3")
                }
                val found = candidates.firstOrNull { py ->
                    runProbe(listOf(py, "-c", "import matanyone, torch, ultralytics; print('OK')"))
                }
                cachedMatAnyonePython = found
                matAnyoneChecked = true
                return found
            }
        }

        /** Sucht das installierte Studio-Worker-Skript (`~/.pocketcraft/scripts/...` oder Repo). */
        fun findMatAnyoneScript(): File? {
            val envPath = System.getenv("POCKETCRAFT_MATANYONE_SCRIPT")?.trim()?.takeIf { it.isNotEmpty() }
            if (envPath != null) {
                File(envPath).takeIf { it.isFile }?.let { return it }
            }
            val home = System.getProperty("user.home").orEmpty()
            if (home.isNotEmpty()) {
                val installed = File(home, ".pocketcraft/scripts/pocketcraft_matanyone_worker.py")
                if (installed.isFile) return installed
            }
            val repoRel = File("scripts/pocketcraft_matanyone_worker.py")
            if (repoRel.isFile) return repoRel
            return null
        }

        fun detectFastBackend(): String? {
            if (fastBackendChecked) return cachedFastBackend
            synchronized(this) {
                if (fastBackendChecked) return cachedFastBackend
                val hasRembg = runProbe(listOf("python3", "-c", "import rembg, PIL, numpy; print('OK')"))
                if (hasRembg) {
                    cachedFastBackend = "rembg"
                    fastBackendChecked = true
                    return cachedFastBackend
                }
                val hasMp = runProbe(listOf("python3", "-c", "import mediapipe, numpy; print('OK')"))
                if (hasMp) {
                    cachedFastBackend = "mediapipe"
                    fastBackendChecked = true
                    return cachedFastBackend
                }
                cachedFastBackend = null
                fastBackendChecked = true
                return null
            }
        }

        private fun runProbe(cmd: List<String>): Boolean = runCatching {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor() == 0 && out.contains("OK")
        }.getOrDefault(false)
    }

    /**
     * Erzeugt eine `width * height` Konfidenzmaske (`0..1`) für ein BGRA-Bild.
     * Gibt `null` zurück, wenn kein Python-KI-Backend verfügbar ist.
     */
    fun segmentBgra(bgra: ByteArray, width: Int, height: Int): FloatArray? {
        if (unavailable) return null
        if (!initialized) {
            initialized = true
            if (!startWorker()) {
                unavailable = true
                return null
            }
        }
        val out = stdin ?: return null
        val inp = stdout ?: return null
        return try {
            val count = width * height
            val rgb = ByteArray(count * 3)
            var p = 0
            while (p < count) {
                val bi = p * 4
                val ri = p * 3
                rgb[ri] = bgra[bi + 2]
                rgb[ri + 1] = bgra[bi + 1]
                rgb[ri + 2] = bgra[bi]
                p++
            }
            out.writeInt(width)
            out.writeInt(height)
            out.write(rgb)
            out.flush()

            val maskBytes = ByteArray(count)
            inp.readFully(maskBytes)
            FloatArray(count) { i -> (maskBytes[i].toInt() and 0xFF) / 255f }
        } catch (e: Exception) {
            System.err.println("[DesktopAiSegmenter] Worker beendet: ${e.message}")
            unavailable = true
            close()
            null
        }
    }

    private fun startWorker(): Boolean {
        val custom = System.getenv("POCKETCRAFT_SEGMENTER_CMD")?.trim()?.takeIf { it.isNotEmpty() }
        val pb = when {
            custom != null -> {
                ProcessBuilder("sh", "-c", custom)
            }
            mode == BackgroundMode.AI_STUDIO -> {
                val matPy = detectMatAnyonePython()
                val matScript = findMatAnyoneScript()
                if (matPy != null && matScript != null) {
                    val args = mutableListOf(
                        matPy, "-u", matScript.absolutePath,
                        "--max-size", studioMaxSize.coerceIn(360, 1440).toString(),
                    )
                    if (studioPoints.isNotEmpty()) {
                        args += "--points-json"
                        args += json.encodeToString(studioPoints)
                    }
                    System.getenv("POCKETCRAFT_MODELS_DIR")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        args += "--models-dir"
                        args += it
                    }
                    ProcessBuilder(args).apply {
                        environment()["PYTORCH_ENABLE_MPS_FALLBACK"] = "1"
                    }
                } else {
                    System.err.println("[DesktopAiSegmenter] MatAnyone nicht gefunden – falle auf schnelles KI-Backend zurück.")
                    buildFastBackendBuilder() ?: return false
                }
            }
            else -> {
                buildFastBackendBuilder() ?: return false
            }
        }
        return runCatching {
            // stderr direkt weiterleiten, damit Status-Logs keinen Pipe-Deadlock auslösen
            pb.redirectError(ProcessBuilder.Redirect.INHERIT)
            val proc = pb.start()
            process = proc
            stdin = DataOutputStream(BufferedOutputStream(proc.outputStream))
            stdout = DataInputStream(BufferedInputStream(proc.inputStream))
            true
        }.getOrDefault(false)
    }

    private fun buildFastBackendBuilder(): ProcessBuilder? {
        val backend = detectFastBackend() ?: return null
        val scriptFile = writeWorkerScript(backend)
        return ProcessBuilder("python3", "-u", scriptFile.absolutePath)
    }

    private fun writeWorkerScript(backend: String): File {
        val file = File(System.getProperty("java.io.tmpdir"), "pocketcraft_seg_$backend.py")
        val source = if (backend == "rembg") {
            """
            import sys, struct
            import numpy as np
            from PIL import Image
            from rembg import remove, new_session

            session = new_session("u2netp")
            stdin = sys.stdin.buffer
            stdout = sys.stdout.buffer
            while True:
                header = stdin.read(8)
                if len(header) < 8:
                    break
                w, h = struct.unpack(">ii", header)
                raw = stdin.read(w * h * 3)
                if len(raw) < w * h * 3:
                    break
                arr = np.frombuffer(raw, dtype=np.uint8).reshape((h, w, 3))
                img = Image.fromarray(arr, mode="RGB")
                mask = remove(img, session=session, only_mask=True)
                mask_bytes = np.asarray(mask.resize((w, h)), dtype=np.uint8).tobytes()
                stdout.write(mask_bytes)
                stdout.flush()
            """.trimIndent()
        } else {
            """
            import sys, struct
            import numpy as np
            import mediapipe as mp

            seg = mp.solutions.selfie_segmentation.SelfieSegmentation(model_selection=1)
            stdin = sys.stdin.buffer
            stdout = sys.stdout.buffer
            while True:
                header = stdin.read(8)
                if len(header) < 8:
                    break
                w, h = struct.unpack(">ii", header)
                raw = stdin.read(w * h * 3)
                if len(raw) < w * h * 3:
                    break
                arr = np.frombuffer(raw, dtype=np.uint8).reshape((h, w, 3))
                res = seg.process(arr)
                mask = np.clip(res.segmentation_mask * 255.0, 0, 255).astype(np.uint8)
                stdout.write(mask.tobytes())
                stdout.flush()
            """.trimIndent()
        }
        file.writeText(source, StandardCharsets.UTF_8)
        return file
    }

    override fun close() {
        runCatching { stdin?.close() }
        runCatching { stdout?.close() }
        runCatching { process?.destroy() }
        stdin = null
        stdout = null
        process = null
    }
}
