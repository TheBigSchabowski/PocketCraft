package com.example.pocketcraft.desktop

import com.example.pocketcraft.engine.PocketScriptPdfManualGenerator
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.engine.SavedProjectFile
import com.example.pocketcraft.model.BackgroundMode
import com.example.pocketcraft.model.VideoProject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File

/**
 * PocketCraft ohne Fenster: wendet ein PocketScript oder ein komplettes `project.json`
 * (inkl. FilmCraft Color Grading, `.cube` LUTs & Hintergrund-Austausch) auf ein Video an.
 *
 * ```
 * PocketCraft --video urlaub.mp4 --script schnitt.pocket --out fertig.mp4
 * PocketCraft --project job/project.json --out job/output.mp4
 * PocketCraft --video gitarre.mp4 --bg-image sterne.png --bg-mode subject --lut kodak2383.cube --out fertig.mp4
 * ```
 */
object CommandLine {

    private val json = Json { ignoreUnknownKeys = true }

    private val usage = """
        PocketCraft – Videoschnitt mit PocketScript

        Ohne Argumente startet die App mit Fenster; "PocketCraft video.mp4" öffnet direkt ein Video.

        Stapelverarbeitung ohne Fenster (auch für Server / SSH Remote-Render):
          --video <datei>        Quellvideo (mp4, mov, mkv, …)
          --project <datei.json> Vollständiges PocketCraft-Projekt (inkl. Grading, LUTs, Hintergrund)
          --script <datei>       PocketScript-Datei (eine Anweisung pro Zeile)
          --run "<befehle>"      PocketScript direkt angeben (mehrere Befehle mit ; trennen)
          --bg-image <bild>      Hintergrundbild setzen (aktiviert automatisch KI-Freistellung)
          --bg-mode <modus>      off | subject | person | studio | chroma
          --lut <datei.cube>     .cube 3D-LUT laden & aktivieren
          --export-pdf <datei>   PocketScript-Anleitung als PDF exportieren
          --out <datei>          Zieldatei (.mp4); ohne --out wird nur das Skript ausgeführt
          --version              Version anzeigen
    """.trimIndent()

    fun run(args: Array<String>): Int {
        val options = mutableMapOf<String, String>()
        var i = 0
        while (i < args.size) {
            when (val arg = args[i]) {
                "--help", "-h" -> {
                    println(usage)
                    return 0
                }
                "--version" -> {
                    println("PocketCraft ${System.getProperty("jpackage.app-version") ?: "(Entwicklungsversion)"}")
                    return 0
                }
                "--video", "--project", "--script", "--run", "--bg-image", "--bg-mode", "--lut", "--export-pdf", "--out" -> {
                    val value = args.getOrNull(i + 1) ?: return fail("Nach $arg fehlt ein Wert.")
                    options[arg] = value
                    i++
                }
                else -> return fail("Unbekanntes Argument '$arg'.")
            }
            i++
        }

        val script = options["--script"]?.let { path ->
            File(path).takeIf { it.isFile }?.readText() ?: return fail("Skriptdatei nicht gefunden: $path")
        } ?: options["--run"]
        options["--export-pdf"]?.let { pdfPath ->
            val target = File(pdfPath).absoluteFile
            target.parentFile?.mkdirs()
            SimplePdfWriter.writeManual(target, PocketScriptPdfManualGenerator.sections)
            println("PDF-Anleitung geschrieben: ${target.path}")
            if (script == null && options["--project"] == null && options["--out"] == null) return 0
        }

        if (script == null && options["--project"] == null && options["--out"] == null) {
            return fail("Nichts zu tun: --project, --script, --run oder --out angeben.")
        }

        val loadedProject: VideoProject? = options["--project"]?.let { path ->
            val file = File(path)
            if (!file.isFile) return fail("Projektdatei nicht gefunden: $path")
            val raw = file.readText()
            runCatching { json.decodeFromString(SavedProjectFile.serializer(), raw).project }
                .getOrElse {
                    runCatching { json.decodeFromString(VideoProject.serializer(), raw) }
                        .getOrElse { return fail("Projektdatei ungültig: ${it.message}") }
                }
        }

        val engine = if (loadedProject != null) ProjectEngine(loadedProject) else ProjectEngine()

        options["--video"]?.let { path ->
            val file = File(path)
            val info = try {
                VideoSource.probe(file)
            } catch (e: Exception) {
                return fail("Video konnte nicht gelesen werden: ${e.message}")
            }
            engine.setVideoSource(file.absolutePath, info.durationMs, file.name)
            // Die Demo-Untertitel/-Overlays des leeren Startprojekts gehören nicht in ein echtes Video
            if (loadedProject == null) engine.executeCommand("clear all")
            println("Video: ${file.name} · ${info.displayWidth}x${info.displayHeight} · ${ProjectEngine.formatSec(info.durationMs)}")
        }

        options["--bg-image"]?.let { imgPath ->
            val imgFile = File(imgPath)
            if (!imgFile.isFile) return fail("Hintergrundbild nicht gefunden: $imgPath")
            engine.setBackgroundImage(imgFile.absolutePath)
            println("Hintergrundbild: ${imgFile.name}")
        }

        options["--bg-mode"]?.let { rawMode ->
            val mode = when (rawMode.lowercase()) {
                "off", "aus", "none" -> BackgroundMode.OFF
                "subject", "ai", "motiv" -> BackgroundMode.AI_SUBJECT
                "person", "selfie" -> BackgroundMode.AI_PERSON
                "studio", "matanyone" -> BackgroundMode.AI_STUDIO
                "chroma", "chromakey", "green" -> BackgroundMode.CHROMA_KEY
                else -> return fail("Unbekannter --bg-mode '$rawMode' (erwartet: off|subject|person|studio|chroma).")
            }
            engine.updateBackground("CLI bg-mode") { it.copy(mode = mode) }
            println("Hintergrund-Modus: ${mode.label}")
        }

        options["--lut"]?.let { lutPath ->
            val res = engine.executeCommand("lut \"$lutPath\"")
            println(res)
            if (res.startsWith("LUT '") && res.contains("nicht gefunden")) return 2
        }

        if (script != null) {
            println(engine.executeCommand(script))
            if (engine.commandHistory.last().isError) return 2
        }

        val out = options["--out"] ?: return 0
        if (engine.project.videoUri == null) return fail("Für --out wird ein Video benötigt (--video oder --project).")
        var lastShown = -5
        val outcome = runBlocking {
            DesktopVideoExporter.export(engine.project, File(out).absoluteFile) { percent ->
                if (percent >= lastShown + 5 || percent == 100) {
                    lastShown = percent
                    println("Export: $percent%")
                    System.out.flush()
                }
            }
        }
        return when (outcome) {
            is DesktopVideoExporter.Outcome.Success -> {
                println("Fertig: ${outcome.file.path}")
                0
            }
            is DesktopVideoExporter.Outcome.Failure -> fail(outcome.message)
        }
    }

    private fun fail(message: String): Int {
        System.err.println(message)
        System.err.println("Hilfe: --help")
        return 1
    }
}
