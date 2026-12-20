package com.example.pocketcraft.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.pocketcraft.model.AspectRatioPreset
import com.example.pocketcraft.model.BackgroundConfig
import com.example.pocketcraft.model.BackgroundFillType
import com.example.pocketcraft.model.BackgroundMode
import com.example.pocketcraft.model.BlurConfig
import com.example.pocketcraft.model.BlurMode
import com.example.pocketcraft.model.BuiltInFont
import com.example.pocketcraft.model.BuiltInLut
import com.example.pocketcraft.model.CanvasOverlay
import com.example.pocketcraft.model.ColorGradeConfig
import com.example.pocketcraft.model.CropZoomState
import com.example.pocketcraft.model.CustomFontEntry
import com.example.pocketcraft.model.CustomLutEntry
import com.example.pocketcraft.model.FilterConfig
import com.example.pocketcraft.model.OverlayKind
import com.example.pocketcraft.model.RemovedRange
import com.example.pocketcraft.model.StudioMaskPoint
import com.example.pocketcraft.model.SubtitleSegment
import com.example.pocketcraft.model.VideoFilterPreset
import com.example.pocketcraft.model.VideoProject
import com.example.pocketcraft.model.defaultDemoOverlays
import com.example.pocketcraft.model.defaultDemoSubtitles
import kotlin.math.roundToInt

/**
 * Protokolleintrag in der Befehlskonsole (inspiriert von storytold/filmcraft JSON/Command-Engine).
 */
data class CommandLogEntry(
    val command: String,
    val response: String,
    val isError: Boolean = false,
)

/**
 * Verfügbare Bearbeitungs-Tabs im Werkzeugbereich (unteres 1/3 im Hochformat, rechtes 1/4 im Querformat).
 */
enum class EditorToolTab(val id: String, val label: String, val iconSymbol: String) {
    TRIM("trim", "Kürzen", "✂️"),
    CROP_ZOOM("crop", "Zoom & Schnitt", "🔍"),
    CAPTIONS("captions", "Untertitel", "💬"),
    TEXT_FONTS("text", "Text & Fonts", "🔤"),
    EMOJIS("emojis", "Emojis", "😎"),
    BLUR_FILTER("fx", "Filter & Blur", "🎨"),
    COLOR_GRADE("grade", "Color", "🎞️"),
    BACKGROUND("bg", "Hintergrund", "🪄"),
}

/**
 * Zentrale nicht-destruktive Video-Engine für PocketCraft.
 *
 * Funktionsweise:
 * 1. Jede Änderung am [VideoProject] läuft über [commitChange], wodurch der vorherige Zustand
 *    mit einer klaren Beschreibung auf dem [undoStack] landet.
 * 2. Alle Touch-Werkzeuge (Pinch-to-Zoom, Trim-Regler, Emoji-Picker, Blur-Zone, Font-Auswahl)
 *    UND der textbasierte Befehls-Interpreter ([executeCommand]) arbeiten auf exakt demselben
 *    Zustandsbaum.
 * 3. Dadurch kann man eine Aktion per Finger im UI machen und sie danach über die 2-Sekunden-Befehlsseite
 *    per `undo` rückgängig machen – oder umgekehrt einen Befehl wie `zoom 2.0` eintippen und den
 *    Schieberegler sofort synchron an Position 2.0x sehen.
 */
class ProjectEngine(initialProject: VideoProject = VideoProject()) {

    /** Aktueller Zustand des Projekts (beobachtbar durch Compose). */
    var project by mutableStateOf(initialProject)
        private set

    /** Aktuelle Abspielposition auf der Timeline in Millisekunden. */
    var playheadMs by mutableLongStateOf(0L)

    /** Ob die Vorschau gerade abspielt. */
    var isPlaying by mutableStateOf(false)

    /** Aktuell ausgewählter Werkzeug-Tab im Menü. */
    var activeTab by mutableStateOf(EditorToolTab.CROP_ZOOM)

    /** Ob das mehrzeilige PocketScript-Code-Fenster im unteren 1/3 (bzw. rechten 1/4) aktiv ist. */
    var isCommandConsoleOpen by mutableStateOf(false)

    /** Aktueller mehrzeiliger Quelltext im PocketScript-Editor. */
    var scriptEditorText by mutableStateOf("")

    /** Ob die PDF-Anleitung für PocketScript gerade als Vorschau-Dialog geöffnet ist. */
    var isPdfManualOpen by mutableStateOf(false)

    /** Live-Video-Scopes (Histogramm & Waveform) in der Vorschau ein-/ausblenden. */
    var showVideoScopes by mutableStateOf(false)

    /** Zuletzt berechnete Live-Scope-Daten (von Android- oder Desktop-Vorschau aktualisiert). */
    var latestScopes by mutableStateOf<VideoScopeData?>(null)

    /** Ob der Higgsfield-Account-/MCP-Dialog geöffnet ist. */
    var isHiggsfieldDialogOpen by mutableStateOf(false)

    /** Ob der SSH-Remote-Render-Dialog geöffnet ist. */
    var isSshDialogOpen by mutableStateOf(false)

    /** Laufender Statushinweis im SSH-Dialog. */
    var sshStatusMessage by mutableStateOf<String?>(null)

    /** Variablen und Funktionen aus PocketScript (`let x = 3`, `def …`) – gelten bis zum App-Ende. */
    val scriptEnv = ScriptEnvironment()

    /** End time (ms) of the last created timed element, used by sequential `+3` time ranges. */
    var lastTimelineEndMs: Long = 0L

    /** Structured output lines from the latest PocketScript execution (shown in the Code Editor strip). */
    var lastScriptOutput by mutableStateOf<List<ScriptOutputLine>>(emptyList())

    /** Aktuell ausgewähltes Overlay auf dem Canvas (zum Verschieben/Bearbeiten). */
    var selectedOverlayId by mutableStateOf<String?>(initialProject.overlays.firstOrNull()?.id)

    /** Overlay, dessen Text gerade im Bearbeiten-Dialog offen ist (Antippen eines ausgewählten Elements). */
    var editingOverlayId by mutableStateOf<String?>(null)

    /** Status-Indikator für die On-Device Auto-Caption Spracherkennung (Pixel 9 SpeechRecognizer). */
    var isListeningForCaptions by mutableStateOf(false)

    /** Statusmeldung für den letzten Export oder Auto-Caption-Lauf. Eine neue Meldung entfernt den Banner-Knopf. */
    private var statusBannerState by mutableStateOf<String?>(null)
    var statusBanner: String?
        get() = statusBannerState
        set(value) {
            statusBannerState = value
            bannerAction = null
        }

    /** Optionaler Knopf im Status-Banner (z.B. "▶ In Fotos ansehen" nach dem Export). */
    data class BannerAction(val label: String, val onClick: () -> Unit)

    var bannerAction by mutableStateOf<BannerAction?>(null)

    // =========================================================================
    // Projekte (Speichern / Laden)
    // =========================================================================

    /** Persistenz-Speicher für Projekte (wird von der MainActivity gesetzt; in Tests optional). */
    var projectStore: ProjectStore? = null
        set(value) {
            field = value
            refreshProjectList()
            scriptEnv.globals.clear()
            value?.loadGlobalVariables()?.forEach { (name, text) -> scriptEnv.globals[name] = ScriptEnvironment.decode(text) }
            scriptEnv.globalFunctions.clear()
            value?.loadGlobalFunctions()?.forEach { (name, source) ->
                PocketScriptInterpreter.parseFunction(source, this)?.let { scriptEnv.globalFunctions[name] = it }
            }
            scriptEnv.globalStyles.clear()
            value?.loadGlobalStyles()?.forEach { (name, style) -> scriptEnv.globalStyles[name] = style }
        }

    /** ID des aktuell geöffneten (bereits mindestens einmal gespeicherten) Projekts. */
    var currentProjectId by mutableStateOf<String?>(null)
        private set

    /** Projektzustand beim letzten Speichern/Laden (zum Erkennen ungespeicherter Änderungen). */
    private var lastSavedProject by mutableStateOf<VideoProject?>(null)

    /** Ob der Projekte-Dialog gerade offen ist. */
    var isProjectsDialogOpen by mutableStateOf(false)

    /** Ob der Befehlsverlauf (`show edits`) gerade als Dialog offen ist. */
    var isEditsDialogOpen by mutableStateOf(false)

    /** Zählt Projektwechsel (Öffnen/Neu), damit ein Befehl nicht im Verlauf des falschen Projekts landet. */
    private var projectGeneration = 0

    /** Liste aller gespeicherten Projekte (neueste zuerst). */
    val savedProjects = mutableStateListOf<ProjectSummary>()

    /** Callback für den Export (von der MainActivity gesetzt, damit auch der Befehl `export` funktioniert). */
    var onExportRequested: (() -> Unit)? = null

    /** Optionales Clipboard-Callback für den Konsolenbefehl `ki` / `prompt`. */
    var onCopyToClipboard: ((String) -> Unit)? = null

    /** Fortschritt eines laufenden Video-Exports (0–100) oder `null`, wenn gerade nicht exportiert wird. */
    var exportProgress by mutableStateOf<Int?>(null)

    val hasUnsavedChanges: Boolean
        get() = lastSavedProject != project

    /** Verschachtelungstiefe laufender Konsolenbefehle (dort wird nicht zusammengefasst). */
    private var commandDepth = 0
    private var lastCoalesceKey: String? = null
    private var lastCoalesceAtMs = 0L

    private data class HistorySnapshot(
        val description: String,
        val state: VideoProject,
    )

    private val undoStack = mutableStateListOf<HistorySnapshot>()
    private val redoStack = mutableStateListOf<HistorySnapshot>()

    /** Verlauf aller ausgeführten Konsolenbefehle und Antworten. */
    val commandHistory = mutableStateListOf(
        CommandLogEntry(
            command = "help",
            response = "FilmCraft Command Engine bereit. Tippe 'undo', 'redo', 'zoom 1.5', 'crop 1:1', 'trim 1.0 10.0', 'text Hallo', 'emoji 🔥', 'blur bokeh 18', 'filter cyberpunk', 'autocaption' oder 'reset'.",
        ),
    )

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoCount: Int get() = undoStack.size
    val redoCount: Int get() = redoStack.size
    val lastUndoLabel: String? get() = undoStack.lastOrNull()?.description

    /**
     * Führt eine zustandsverändernde Operation auf dem Projekt aus und speichert den
     * vorherigen Zustand auf dem Undo-Stack.
     */
    fun commitChange(
        description: String,
        coalesceKey: String? = null,
        transform: (VideoProject) -> VideoProject,
    ) {
        var next = transform(project)
        // Bei einem echten Video ist die Länge fest vorgegeben: PocketScript-Befehle dürfen die
        // Timeline nicht über das Videoende hinaus "verlängern" (sonst läuft die Vorschau ins Leere).
        if (next.videoUri != null && next.videoUri == project.videoUri && next.sourceDurationMs != project.sourceDurationMs) {
            next = next.clampedToDuration(project.sourceDurationMs)
        }
        // Der Befehlsverlauf gehört nicht zum Bearbeitungsstand: `reset` & Co. dürfen ihn nicht leeren
        if (next.commandLog != project.commandLog) next = next.copy(commandLog = project.commandLog)
        if (next == project) return

        // Schnelle Folge-Änderungen derselben Geste (Slider ziehen, Pinch-Zoom, Overlay ziehen)
        // werden zu EINEM Undo-Schritt zusammengefasst, statt den Undo-Stack zu fluten.
        val now = System.currentTimeMillis()
        val coalesce = coalesceKey != null &&
            commandDepth == 0 &&
            coalesceKey == lastCoalesceKey &&
            now - lastCoalesceAtMs < 900L &&
            undoStack.isNotEmpty()
        if (coalesce) {
            val top = undoStack.removeAt(undoStack.lastIndex)
            undoStack.add(top.copy(description = description))
        } else {
            undoStack.add(HistorySnapshot(description = description, state = project))
            if (undoStack.size > 80) {
                undoStack.removeAt(0)
            }
        }
        lastCoalesceKey = if (commandDepth == 0) coalesceKey else null
        lastCoalesceAtMs = now
        redoStack.clear()
        project = next
        clampPlayhead()
    }

    private fun clampPlayhead() {
        if (playheadMs < project.trimStartMs) playheadMs = project.trimStartMs
        if (playheadMs > project.trimEndMs) playheadMs = project.trimEndMs
    }

    /**
     * Rückt die Demo-Vorschau um [deltaMs] weiter: springt über herausgeschnittene Bereiche
     * und beginnt am Trim-Ende wieder beim Trim-Start.
     */
    fun advancePlayhead(deltaMs: Long) {
        val p = project
        var next = playheadMs + deltaMs
        if (next < p.trimStartMs) next = p.trimStartMs
        next = p.resolvePlayablePosition(next)
        if (next >= p.trimEndMs) {
            next = p.resolvePlayablePosition(p.trimStartMs)
        }
        playheadMs = next
    }

    /**
     * Übernimmt die tatsächliche Länge des geladenen Videos (vom Player gemeldet),
     * OHNE Schnitte, Untertitel usw. zurückzusetzen und ohne Undo-Eintrag.
     */
    fun syncRealVideoDuration(durationMs: Long) {
        if (durationMs <= 0L || project.videoUri == null) return
        if (durationMs == project.sourceDurationMs) return
        val wasFullLength = project.trimEndMs >= project.sourceDurationMs - 200L
        var synced = project.clampedToDuration(durationMs)
        if (wasFullLength) synced = synced.copy(trimEndMs = durationMs)
        val savedWasInSync = lastSavedProject == project
        project = synced
        if (savedWasInSync) lastSavedProject = synced
        clampPlayhead()
    }

    /** Fügt einen herausgeschnittenen Bereich hinzu (überlappende Bereiche werden zusammengeführt). */
    fun addRemovedRange(startMs: Long, endMs: Long): Boolean {
        val s = minOf(startMs, endMs).coerceAtLeast(0L)
        val e = maxOf(startMs, endMs).coerceAtMost(project.sourceDurationMs)
        if (e - s < 100L) return false
        commitChange("Bereich ${formatSec(s)}–${formatSec(e)} herausgeschnitten") { p ->
            val merged = mutableListOf<RemovedRange>()
            for (r in (p.removedRanges + RemovedRange(s, e)).sortedBy { it.startMs }) {
                val last = merged.lastOrNull()
                if (last != null && r.startMs <= last.endMs) {
                    merged[merged.lastIndex] = last.copy(endMs = maxOf(last.endMs, r.endMs))
                } else {
                    merged.add(r)
                }
            }
            p.copy(removedRanges = merged)
        }
        playheadMs = project.resolvePlayablePosition(playheadMs)
        return true
    }

    // =========================================================================
    // Projekte: Speichern, Laden, Neu, Löschen
    // =========================================================================

    fun refreshProjectList() {
        val list = projectStore?.list().orEmpty()
        savedProjects.clear()
        savedProjects.addAll(list)
    }

    /** Speichert das aktuelle Projekt (legt beim ersten Mal ein neues Projekt an). */
    fun saveCurrentProject(newTitle: String? = null): String {
        val cleanTitle = newTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanTitle != null && cleanTitle != project.title) {
            commitChange("Projekt umbenannt in '$cleanTitle'") { it.copy(title = cleanTitle) }
        }
        val store = projectStore
            ?: return "Projekt '${project.title}' bereit (im Arbeitsspeicher)."
        val id = currentProjectId ?: newProjectId()
        return try {
            store.save(id, project)
            currentProjectId = id
            lastSavedProject = project
            refreshProjectList()
            "Projekt '${project.title}' gespeichert."
        } catch (e: Exception) {
            "Speichern fehlgeschlagen: ${e.message}"
        }
    }

    /** Speichert das aktuelle Projekt als NEUES Projekt unter einem neuen Namen. */
    fun saveProjectAs(title: String): String {
        val clean = title.trim().ifEmpty { "${project.title} (Kopie)" }
        currentProjectId = null
        lastSavedProject = null
        return saveCurrentProject(clean)
    }

    /** Speichert still im Hintergrund, falls es ungespeicherte Änderungen gibt. */
    fun autosave() {
        if (projectStore == null || !hasUnsavedChanges) return
        // Unberührtes Demo-Projekt nicht als eigenes Projekt anlegen
        if (currentProjectId == null && undoStack.isEmpty()) return
        saveCurrentProject()
    }

    fun openProject(id: String): String {
        val store = projectStore ?: return "Kein Projektspeicher verfügbar."
        if (id == currentProjectId && !hasUnsavedChanges) {
            return "Projekt '${project.title}' ist bereits geöffnet."
        }
        autosave()
        val saved = store.load(id) ?: return "Projekt konnte nicht geladen werden."
        replaceProject(saved.project)
        currentProjectId = saved.id
        lastSavedProject = saved.project
        store.setLastOpened(saved.id)
        refreshProjectList()
        return "Projekt '${saved.project.title}' geöffnet."
    }

    /** Sucht ein Projekt per Name (Teilstring) oder Listennummer (1 = neuestes). */
    fun findProject(query: String): ProjectSummary? {
        refreshProjectList()
        val q = query.trim().lowercase()
        q.toIntOrNull()?.let { idx -> return savedProjects.getOrNull(idx - 1) }
        return savedProjects.firstOrNull { it.title.lowercase() == q }
            ?: savedProjects.firstOrNull { it.title.lowercase().contains(q) }
    }

    fun createNewProject(title: String? = null): String {
        autosave()
        val nextNumber = savedProjects.size + 1
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: "Projekt $nextNumber"
        replaceProject(VideoProject(title = cleanTitle, customFonts = project.customFonts))
        currentProjectId = null
        lastSavedProject = null
        return "Neues Projekt '$cleanTitle' erstellt (wird beim Speichern angelegt)."
    }

    fun deleteProject(id: String): String {
        val store = projectStore ?: return "Kein Projektspeicher verfügbar."
        val title = savedProjects.firstOrNull { it.id == id }?.title ?: "Projekt"
        store.delete(id)
        if (id == currentProjectId) {
            currentProjectId = null
            lastSavedProject = null
        }
        refreshProjectList()
        return "Projekt '$title' gelöscht."
    }

    /** Lädt beim App-Start das zuletzt geöffnete Projekt. */
    fun restoreLastSession() {
        val store = projectStore ?: return
        val id = store.lastOpenedId() ?: return
        val saved = store.load(id) ?: return
        replaceProject(saved.project)
        currentProjectId = saved.id
        lastSavedProject = saved.project
    }

    private fun replaceProject(newProject: VideoProject) {
        isPlaying = false
        undoStack.clear()
        redoStack.clear()
        lastCoalesceKey = null
        projectGeneration++
        isEditsDialogOpen = false
        editingOverlayId = null
        lastTimelineEndMs = 0L
        lastScriptOutput = emptyList()
        project = newProject
        restoreScriptEnvFromProject(newProject)
        playheadMs = newProject.resolvePlayablePosition(newProject.trimStartMs)
        selectedOverlayId = newProject.overlays.firstOrNull()?.id
    }

    /** Restores project-scoped variables, functions, and styles from [p] into [scriptEnv]. */
    private fun restoreScriptEnvFromProject(p: VideoProject) {
        scriptEnv.variables.clear()
        p.variables.forEach { (name, text) -> scriptEnv.variables[name] = ScriptEnvironment.decode(text) }
        scriptEnv.functions.clear()
        p.functions.forEach { (name, source) ->
            PocketScriptInterpreter.parseFunction(source, this)?.let { scriptEnv.functions[name] = it }
        }
        scriptEnv.styles.clear()
        p.styles.forEach { (name, style) -> scriptEnv.styles[name] = style }
    }

    /** Clamps [ms] into the playable trim range and jumps over any removed middle ranges. */
    fun clampPlayheadTo(ms: Long) {
        playheadMs = project.resolvePlayablePosition(ms.coerceIn(project.trimStartMs, project.trimEndMs))
    }

    private fun newProjectId(): String = "p_${System.currentTimeMillis()}"

    /**
     * Macht den letzten Bearbeitungsschritt rückgängig (`undo`).
     */
    fun undo(): String {
        if (undoStack.isEmpty()) {
            return "Nichts zum Rückgängigmachen (Undo-Stack ist leer)."
        }
        val snapshot = undoStack.removeAt(undoStack.lastIndex)
        redoStack.add(HistorySnapshot(description = snapshot.description, state = project))
        project = snapshot.state.copy(commandLog = project.commandLog)
        restoreScriptEnvFromProject(project)
        lastCoalesceKey = null
        clampPlayhead()
        return "Rückgängig gemacht: ${snapshot.description}"
    }

    /**
     * Stellt den zuletzt rückgängig gemachten Schritt wieder her (`redo`).
     */
    fun redo(): String {
        if (redoStack.isEmpty()) {
            return "Nichts zum Wiederherstellen (Redo-Stack ist leer)."
        }
        val snapshot = redoStack.removeAt(redoStack.lastIndex)
        undoStack.add(HistorySnapshot(description = snapshot.description, state = project))
        project = snapshot.state.copy(commandLog = project.commandLog)
        restoreScriptEnvFromProject(project)
        lastCoalesceKey = null
        clampPlayhead()
        return "Wiederhergestellt: ${snapshot.description}"
    }

    // =========================================================================
    // Direkt-Methoden für UI & Gesten
    // =========================================================================

    fun setZoomAndPan(
        zoom: Float = project.transform.zoom,
        panX: Float = project.transform.panX,
        panY: Float = project.transform.panY,
        clearTimedZoom: Boolean = false,
    ) {
        val clampedZoom = zoom.coerceIn(0.1f, 5.0f)
        val clampedPanX = panX.coerceIn(-1.0f, 1.0f)
        val clampedPanY = panY.coerceIn(-1.0f, 1.0f)
        commitChange("Zoom ${(clampedZoom * 10).roundToInt() / 10f}x", coalesceKey = if (clearTimedZoom) null else "zoom") { p ->
            val updatedSpans = if (clearTimedZoom) {
                p.timedFormatSpans.mapNotNull { span ->
                    val hasAnimatedZoomPan = span.panXEnd != null || span.panYEnd != null
                    val stripped = span.copy(
                        zoom = null,
                        zoomEnd = null,
                        panX = if (hasAnimatedZoomPan) null else span.panX,
                        panXEnd = null,
                        panY = if (hasAnimatedZoomPan) null else span.panY,
                        panYEnd = null,
                    )
                    if (!stripped.hasAnyEffect()) null else stripped
                }
            } else {
                p.timedFormatSpans
            }
            p.copy(
                transform = p.transform.copy(
                    zoom = clampedZoom,
                    panX = clampedPanX,
                    panY = clampedPanY,
                ),
                timedFormatSpans = updatedSpans,
            )
        }
    }

    /** Setzt Zoom, Pan, Rotation (2D & 3D), Kanten-Zuschnitt sowie zeitgebundene Spans zurück. */
    fun resetZoomAndCrop() {
        commitChange("Zoom & Zuschnitt zurückgesetzt") { p ->
            val cleanedSpans = p.timedFormatSpans.mapNotNull { span ->
                val stripped = span.copy(
                    cropLeft = null,
                    cropTop = null,
                    cropRight = null,
                    cropBottom = null,
                    panX = null,
                    panY = null,
                    panXEnd = null,
                    panYEnd = null,
                    zoom = null,
                    zoomEnd = null,
                    rotationDegrees = null,
                    rotationEndDegrees = null,
                    rotationXDegrees = null,
                    rotationXEndDegrees = null,
                    rotationYDegrees = null,
                    rotationYEndDegrees = null,
                )
                if (!stripped.hasAnyEffect()) null else stripped
            }
            p.copy(
                transform = CropZoomState(),
                timedFormatSpans = cleanedSpans,
            )
        }
    }

    fun setCropMargins(left: Float, top: Float, right: Float, bottom: Float) {
        val safeLeft = left.coerceIn(0f, 0.98f)
        val safeTop = top.coerceIn(0f, 0.98f)
        val safeRight = right.coerceIn((safeLeft + 0.02f).coerceAtMost(1.0f), 1.0f)
        val safeBottom = bottom.coerceIn((safeTop + 0.02f).coerceAtMost(1.0f), 1.0f)
        commitChange("Bild kleiner geschnitten", coalesceKey = "crop") { p ->
            p.copy(
                transform = p.transform.copy(
                    cropLeft = safeLeft,
                    cropTop = safeTop,
                    cropRight = safeRight,
                    cropBottom = safeBottom,
                ),
            )
        }
    }

    fun setRotation(degrees: Float) {
        val norm = ((degrees % 360f) + 360f) % 360f
        commitChange("Rotation ${norm.roundToInt()}°") { p ->
            p.copy(transform = p.transform.copy(rotationDegrees = norm))
        }
    }

    /** Setzt globale 2D- (Z) und 3D-Achsen-Drehung (X waagerecht, Y senkrecht um eigene Achse). */
    fun setAxisRotation(
        rotationZ: Float = project.transform.rotationDegrees,
        rotationX: Float = project.transform.rotationXDegrees,
        rotationY: Float = project.transform.rotationYDegrees,
        clearTimedRotation: Boolean = false,
        clearTimedZ: Boolean = clearTimedRotation,
        clearTimedX: Boolean = clearTimedRotation,
        clearTimedY: Boolean = clearTimedRotation,
    ) {
        val normZ = ((rotationZ % 360f) + 360f) % 360f
        val normX = ((rotationX % 360f) + 360f) % 360f
        val normY = ((rotationY % 360f) + 360f) % 360f
        val label = buildList {
            if (normZ != 0f || (normX == 0f && normY == 0f)) add("Z ${normZ.roundToInt()}°")
            if (normY != 0f) add("Y ${normY.roundToInt()}°")
            if (normX != 0f) add("X ${normX.roundToInt()}°")
        }.joinToString(" · ")
        commitChange("Drehung $label") { p ->
            val updatedSpans = if (clearTimedZ || clearTimedX || clearTimedY) {
                p.timedFormatSpans.mapNotNull { span ->
                    val stripped = span.copy(
                        rotationDegrees = if (clearTimedZ) null else span.rotationDegrees,
                        rotationEndDegrees = if (clearTimedZ) null else span.rotationEndDegrees,
                        rotationXDegrees = if (clearTimedX) null else span.rotationXDegrees,
                        rotationXEndDegrees = if (clearTimedX) null else span.rotationXEndDegrees,
                        rotationYDegrees = if (clearTimedY) null else span.rotationYDegrees,
                        rotationYEndDegrees = if (clearTimedY) null else span.rotationYEndDegrees,
                    )
                    if (!stripped.hasAnyEffect()) null else stripped
                }
            } else {
                p.timedFormatSpans
            }
            p.copy(
                transform = p.transform.copy(
                    rotationDegrees = normZ,
                    rotationXDegrees = normX,
                    rotationYDegrees = normY,
                ),
                timedFormatSpans = updatedSpans,
            )
        }
    }

    fun setAspectRatio(preset: AspectRatioPreset) {
        commitChange("Format ${preset.label}") { p ->
            p.copy(aspectRatio = preset)
        }
    }

    fun setTrimRange(startMs: Long, endMs: Long) {
        val safeStart = startMs.coerceIn(0L, (project.sourceDurationMs - 500L).coerceAtLeast(0L))
        val safeEnd = endMs.coerceIn(safeStart + 500L, project.sourceDurationMs)
        commitChange("Clip gekürzt (${formatSec(safeStart)} - ${formatSec(safeEnd)})", coalesceKey = "trim") { p ->
            p.copy(trimStartMs = safeStart, trimEndMs = safeEnd)
        }
    }

    fun splitAtPlayhead() {
        val current = playheadMs
        if (current <= project.trimStartMs + 500L || current >= project.trimEndMs - 500L) {
            statusBanner = "Playhead muss für Schnitt mindestens 0,5s vom Rand entfernt sein."
            return
        }
        // Schneidet den vorderen Teil bis zum Playhead weg oder setzt In-Point auf Playhead
        commitChange("Schnitt bei ${formatSec(current)}") { p ->
            p.copy(trimStartMs = current)
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        commitChange("Geschwindigkeit ${clamped}x") { p ->
            p.copy(playbackSpeed = clamped)
        }
    }

    fun setFilterPreset(preset: VideoFilterPreset, intensity: Float = project.filter.intensity) {
        commitChange("Filter ${preset.displayName}") { p ->
            p.copy(filter = p.filter.copy(preset = preset, intensity = intensity.coerceIn(0f, 1f)))
        }
    }

    fun updateFilterAdjustments(
        intensity: Float = project.filter.intensity,
        brightness: Float = project.filter.brightnessOffset,
        contrast: Float = project.filter.contrastMultiplier,
        saturation: Float = project.filter.saturationMultiplier,
        vignette: Float = project.filter.vignetteStrength,
    ) {
        commitChange("Farbkorrektur angepasst", coalesceKey = "filteradj") { p ->
            p.copy(
                filter = p.filter.copy(
                    intensity = intensity.coerceIn(0f, 1f),
                    brightnessOffset = brightness.coerceIn(-0.5f, 0.5f),
                    contrastMultiplier = contrast.coerceIn(0.5f, 2.0f),
                    saturationMultiplier = saturation.coerceIn(0.0f, 2.5f),
                    vignetteStrength = vignette.coerceIn(0.0f, 1.0f),
                ),
            )
        }
    }

    fun setBlur(
        mode: BlurMode = project.blur.mode,
        radiusPx: Float = project.blur.radiusPx,
        centerX: Float = project.blur.zoneCenterX,
        centerY: Float = project.blur.zoneCenterY,
        width: Float = project.blur.zoneWidth,
        height: Float = project.blur.zoneHeight,
    ) {
        commitChange("Blur: ${mode.label}", coalesceKey = "blur") { p ->
            p.copy(
                blur = BlurConfig(
                    mode = mode,
                    radiusPx = radiusPx.coerceIn(0f, 45f),
                    zoneCenterX = centerX.coerceIn(0.1f, 0.9f),
                    zoneCenterY = centerY.coerceIn(0.1f, 0.9f),
                    zoneWidth = width.coerceIn(0.15f, 0.9f),
                    zoneHeight = height.coerceIn(0.12f, 0.9f),
                ),
            )
        }
    }

    /** Aktuelles Color Grading zum Zeitpunkt [atMs]. */
    fun currentColorGrade(atMs: Long = playheadMs): ColorGradeConfig = project.colorGradeAt(atMs)

    /** Aktualisiert FilmCraft-Color-Grading-Regler (mit Undo-Coalescing beim Ziehen). */
    fun updateColorGrade(
        description: String = "Color Grading angepasst",
        coalesceKey: String? = "grade",
        transform: (ColorGradeConfig) -> ColorGradeConfig,
    ) {
        commitChange(description, coalesceKey = coalesceKey) { p ->
            p.copy(colorGrade = transform(p.colorGrade))
        }
    }

    /** Setzt alle Color-Grading-Regler und aktive LUT auf neutral zurück. */
    fun resetColorGrade() {
        commitChange("Color Grading zurückgesetzt") { p ->
            p.copy(colorGrade = ColorGradeConfig())
        }
    }

    /** Setzt eine eingebaute oder benutzerdefinierte `.cube`-LUT samt Intensität. */
    fun setLut(lutId: String?, intensity: Float = project.colorGrade.lutIntensity) {
        val label = when {
            lutId.isNullOrBlank() || lutId == BuiltInLut.NONE.id -> "Keine LUT"
            else -> BuiltInLut.entries.firstOrNull { it.id == lutId }?.displayName
                ?: project.customLuts.firstOrNull { it.id == lutId }?.displayName
                ?: lutId.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        }
        commitChange("LUT: $label") { p ->
            p.copy(
                colorGrade = p.colorGrade.copy(
                    lutId = if (lutId == BuiltInLut.NONE.id) null else lutId,
                    lutIntensity = intensity.coerceIn(0f, 1f),
                ),
            )
        }
    }

    /** Registriert eine importierte `.cube` 3D-LUT im Projekt und aktiviert sie sofort. */
    fun registerCustomLut(displayName: String, filePath: String): CustomLutEntry {
        val cleanId = "lut_${displayName.lowercase().replace(Regex("[^a-z0-9]"), "_")}_${project.customLuts.size + 1}"
        val entry = CustomLutEntry(id = cleanId, displayName = displayName, filePath = filePath)
        commitChange("LUT importiert: $displayName") { p ->
            p.copy(
                customLuts = p.customLuts + entry,
                colorGrade = p.colorGrade.copy(lutId = cleanId, lutIntensity = 1.0f),
            )
        }
        return entry
    }

    /** Aktualisiert Einstellungen des hybriden Hintergrund-Austauschs. */
    fun updateBackground(
        description: String = "Hintergrund angepasst",
        coalesceKey: String? = "bg",
        transform: (BackgroundConfig) -> BackgroundConfig,
    ) {
        commitChange(description, coalesceKey = coalesceKey) { p ->
            p.copy(background = transform(p.background))
        }
    }

    /** Setzt ein Hintergrundbild und aktiviert bei Bedarf automatisch KI-Motiv-Freistellung. */
    fun setBackgroundImage(path: String, autoEnableMode: Boolean = true) {
        commitChange("Hintergrundbild gesetzt") { p ->
            val mode = if (autoEnableMode && p.background.mode == BackgroundMode.OFF) {
                BackgroundMode.AI_SUBJECT
            } else {
                p.background.mode
            }
            p.copy(
                background = p.background.copy(
                    mode = mode,
                    fillType = BackgroundFillType.IMAGE,
                    imagePath = path,
                ),
            )
        }
    }

    /** Setzt ein Hintergrundvideo und aktiviert bei Bedarf automatisch KI-Motiv-Freistellung. */
    fun setBackgroundVideo(path: String, autoEnableMode: Boolean = true) {
        commitChange("Hintergrundvideo gesetzt") { p ->
            val mode = if (autoEnableMode && p.background.mode == BackgroundMode.OFF) {
                BackgroundMode.AI_SUBJECT
            } else {
                p.background.mode
            }
            p.copy(
                background = p.background.copy(
                    mode = mode,
                    fillType = BackgroundFillType.VIDEO,
                    videoPath = path,
                ),
            )
        }
    }

    fun addTextOverlay(
        text: String,
        fontId: String = project.activeFontId,
        colorArgb: Long = 0xFF00E5FF,
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val newId = "ov_text_${project.overlays.size + 1}_${clean.hashCode()}"
        val overlay = CanvasOverlay(
            id = newId,
            kind = OverlayKind.TEXT,
            content = clean,
            xPercent = 0.5f,
            yPercent = (0.25f + (project.overlays.size % 4) * 0.12f).coerceIn(0.15f, 0.75f),
            scale = 1.0f,
            fontId = fontId,
            colorArgb = colorArgb,
            startMs = project.trimStartMs,
            endMs = project.trimEndMs,
        )
        commitChange("Text hinzugefügt: \"$clean\"") { p ->
            p.copy(overlays = p.overlays + overlay)
        }
        selectedOverlayId = newId
    }

    fun addEmojiOverlay(emoji: String) {
        val clean = emoji.trim()
        if (clean.isEmpty()) return
        val newId = "ov_emoji_${project.overlays.size + 1}_${clean.hashCode()}"
        val overlay = CanvasOverlay(
            id = newId,
            kind = OverlayKind.EMOJI,
            content = clean,
            xPercent = (0.3f + (project.overlays.size % 5) * 0.11f).coerceIn(0.2f, 0.8f),
            yPercent = (0.3f + (project.overlays.size % 3) * 0.15f).coerceIn(0.2f, 0.7f),
            scale = 1.3f,
            startMs = project.trimStartMs,
            endMs = project.trimEndMs,
        )
        commitChange("Emoji hinzugefügt: $clean") { p ->
            p.copy(overlays = p.overlays + overlay)
        }
        selectedOverlayId = newId
    }

    fun moveOverlay(id: String, newXPercent: Float, newYPercent: Float) {
        val target = project.overlays.firstOrNull { it.id == id } ?: return
        val clampedX = newXPercent.coerceIn(0.05f, 0.95f)
        val clampedY = newYPercent.coerceIn(0.05f, 0.95f)
        commitChange("Overlay '${target.content}' verschoben", coalesceKey = "move:$id") { p ->
            p.copy(
                overlays = p.overlays.map {
                    if (it.id == id) it.copy(xPercent = clampedX, yPercent = clampedY) else it
                },
            )
        }
    }

    fun scaleOverlay(id: String, newScale: Float, newRotation: Float? = null) {
        commitChange("Overlay skaliert", coalesceKey = "scale:$id") { p ->
            p.copy(
                overlays = p.overlays.map {
                    if (it.id == id) {
                        it.copy(
                            scale = newScale.coerceIn(0.4f, 3.5f),
                            rotationDegrees = newRotation ?: it.rotationDegrees,
                        )
                    } else {
                        it
                    }
                },
            )
        }
    }

    /** Ändert den Inhalt eines vorhandenen Text- oder Emoji-Overlays (Bearbeiten-Dialog). */
    fun updateOverlayContent(id: String, newContent: String) {
        val clean = newContent.trim()
        val target = project.overlays.firstOrNull { it.id == id } ?: return
        if (clean.isEmpty() || clean == target.content) return
        commitChange("Text geändert: \"$clean\"") { p ->
            p.copy(overlays = p.overlays.map { if (it.id == id) it.copy(content = clean) else it })
        }
    }

    fun removeOverlay(id: String) {
        val target = project.overlays.firstOrNull { it.id == id } ?: return
        commitChange("Overlay '${target.content}' gelöscht") { p ->
            p.copy(overlays = p.overlays.filterNot { it.id == id })
        }
        if (selectedOverlayId == id) {
            selectedOverlayId = project.overlays.firstOrNull()?.id
        }
        if (editingOverlayId == id) editingOverlayId = null
    }

    fun selectFont(fontId: String) {
        commitChange("Schriftart geändert ($fontId)") { p ->
            val updatedOverlays = p.overlays.map { ov ->
                if (ov.id == selectedOverlayId && ov.kind == OverlayKind.TEXT) {
                    ov.copy(fontId = fontId)
                } else {
                    ov
                }
            }
            val updatedSubs = p.subtitles.map { sub ->
                sub.copy(fontId = fontId)
            }
            p.copy(
                activeFontId = fontId,
                overlays = updatedOverlays,
                subtitles = updatedSubs,
            )
        }
    }

    fun registerCustomFont(displayName: String, filePath: String): CustomFontEntry {
        val id = "custom_${displayName.lowercase().replace(Regex("[^a-z0-9]"), "_")}_${project.customFonts.size + 1}"
        val entry = CustomFontEntry(id = id, displayName = displayName, filePath = filePath)
        commitChange("Eigene Schriftart importiert: $displayName") { p ->
            p.copy(
                customFonts = p.customFonts + entry,
                activeFontId = id,
                subtitles = p.subtitles.map { it.copy(fontId = id) },
            )
        }
        return entry
    }

    fun addOrUpdateSubtitle(text: String, startMs: Long = playheadMs, durationMs: Long = 3_000L) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val safeStart = startMs.coerceIn(0L, (project.sourceDurationMs - 500L).coerceAtLeast(0L))
        val safeEnd = (safeStart + durationMs).coerceAtMost(project.sourceDurationMs)
        val sub = SubtitleSegment(
            id = "sub_${project.subtitles.size + 1}_${clean.hashCode()}",
            startMs = safeStart,
            endMs = safeEnd,
            text = clean,
            fontId = project.activeFontId,
        )
        commitChange("Untertitel hinzugefügt: \"$clean\"") { p ->
            p.copy(subtitles = (p.subtitles + sub).sortedBy { it.startMs })
        }
    }

    fun updateSubtitleText(id: String, newText: String) {
        commitChange("Untertitel bearbeitet") { p ->
            p.copy(
                subtitles = p.subtitles.map {
                    if (it.id == id) it.copy(text = newText) else it
                },
            )
        }
    }

    fun removeSubtitle(id: String) {
        commitChange("Untertitel gelöscht") { p ->
            p.copy(subtitles = p.subtitles.filterNot { it.id == id })
        }
    }

    /**
     * Erzeugt intelligente Auto-Captions (entweder aus diktiertem Text des Pixel 9 SpeechRecognizers
     * oder als rhythmische Wort-für-Wort-Segmentierung über die Videodauer).
     */
    fun generateAutoCaptions(spokenTranscript: String? = null) {
        val rawText = spokenTranscript?.takeIf { it.isNotBlank() }
            ?: "Hey Leute willkommen zum neuen Pixel 9 Video! Heute schneiden wir direkt auf dem Handy mit Zoom, eigenen Fonts, Blur und der schnellen Befehls-Konsole."

        val words = rawText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val chunkSize = 5
        val chunks = words.chunked(chunkSize).map { it.joinToString(" ") }
        if (chunks.isEmpty()) return

        val totalMs = project.trimmedDurationMs
        val perChunkMs = (totalMs / chunks.size).coerceAtLeast(250L)

        val generated = chunks.mapIndexedNotNull { index, chunkText ->
            val start = (project.trimStartMs + index * perChunkMs).coerceAtMost(project.trimEndMs)
            val end = if (index == chunks.lastIndex) {
                project.trimEndMs
            } else {
                (start + perChunkMs).coerceAtMost(project.trimEndMs)
            }
            if (end <= start) {
                null
            } else {
                SubtitleSegment(
                    id = "auto_sub_${index + 1}",
                    startMs = start,
                    endMs = end,
                    text = chunkText,
                    fontId = project.activeFontId,
                )
            }
        }
        if (generated.isEmpty()) return

        commitChange("Auto-Captions generiert (${generated.size} Segmente)") { p ->
            p.copy(subtitles = generated)
        }
        statusBanner = "Auto-Captions erstellt: ${generated.size} Untertitel-Segmente synchronisiert."
    }

    fun setVideoSource(uriString: String?, durationMs: Long, title: String = "Pixel 9 Video") {
        val safeDuration = durationMs.coerceAtLeast(2_000L)
        val defaultSubMap = defaultDemoSubtitles().associateBy { it.id }
        val defaultOverlayMap = defaultDemoOverlays().associateBy { it.id }
        commitChange("Video geladen: $title") { p ->
            val isNewRealVideo = uriString != null && uriString != p.videoUri
            // Strip unmodified demo placeholders when loading a real video so they do not stick onto user clips
            val cleanedSubs = if (uriString != null) {
                p.subtitles.filterNot { sub -> defaultSubMap[sub.id] == sub }
            } else {
                p.subtitles
            }
            val cleanedOverlays = if (uriString != null) {
                p.overlays.filterNot { ov -> defaultOverlayMap[ov.id] == ov }
            } else {
                p.overlays
            }
            p.copy(
                title = title,
                videoUri = uriString,
                sourceDurationMs = safeDuration,
                trimStartMs = 0L,
                trimEndMs = safeDuration,
                cutMarkers = emptyList(),
                removedRanges = emptyList(),
                timedFormatSpans = if (isNewRealVideo) emptyList() else p.timedFormatSpans,
                subtitles = cleanedSubs,
                overlays = cleanedOverlays,
            )
        }
        lastTimelineEndMs = 0L
        if (selectedOverlayId != null && project.overlays.none { it.id == selectedOverlayId }) {
            selectedOverlayId = project.overlays.firstOrNull()?.id
        }
        playheadMs = 0L
    }

    // =========================================================================
    // FilmCraft Command Interpreter (für die 2-Sekunden-Befehlsseite)
    // =========================================================================

    /**
     * Parst und führt einen Textbefehl aus der Befehlskonsole aus.
     * Unterstützt natürliche Kurz-Kommandos wie `undo`, `redo`, `zoom 1.8`, `crop 1:1`,
     * `trim 2 12`, `filter cyberpunk`, `blur bokeh 20`, `text Hallo Welt`, `emoji 🔥`, `autocaption`, `reset`.
     */
    fun executeCommand(rawInput: String): String {
        val before = project
        val generationBefore = projectGeneration
        commandDepth++
        try {
            return executeCommandInternal(rawInput)
        } finally {
            commandDepth--
            if (commandDepth == 0) {
                syncProjectVariables()
                recordInCommandLog(rawInput, before, generationBefore)
            }
        }
    }

    /**
     * Hängt eine Konsolen-Eingabe an den Befehlsverlauf des Projekts an – aber nur, wenn sie das Projekt
     * geändert hat (reine Anzeige-Befehle wie `texts` oder `help` bleiben draußen) und nicht gerade
     * das Projekt gewechselt wurde (`open`, `new`).
     */
    private fun recordInCommandLog(rawInput: String, before: VideoProject, generationBefore: Int) {
        val command = rawInput.trim()
        if (command.isEmpty() || projectGeneration != generationBefore) return
        if (project.copy(commandLog = before.commandLog) == before) return
        // Endet der Befehl mit einem gespeicherten Stand (`save`, Skript mit `save` am Ende), soll der
        // Verlaufs-Eintrag das Projekt nicht gleich wieder als "ungespeichert" markieren.
        val wasSaved = lastSavedProject == project
        project = project.copy(commandLog = (project.commandLog + command).takeLast(MAX_COMMAND_LOG))
        val id = currentProjectId
        val store = projectStore
        if (wasSaved && id != null && store != null && runCatching { store.save(id, project) }.isSuccess) {
            lastSavedProject = project
        }
    }

    /** `show edits`: alle Befehle, die dieses Projekt bisher geändert haben. */
    private fun showEdits(): String {
        val log = project.commandLog
        if (log.isEmpty()) return "Noch keine Befehle in diesem Projekt aufgezeichnet."
        isEditsDialogOpen = true
        val noun = if (log.size == 1) "Befehl" else "Befehle"
        return "${log.size} $noun in diesem Projekt: " +
            log.mapIndexed { i, cmd -> "${i + 1}. ${cmd.lines().joinToString("; ") { it.trim() }}" }.joinToString(" · ")
    }

    /** `clear edits`: leert den Befehlsverlauf (das Video selbst bleibt, wie es ist). */
    private fun clearEdits(): String {
        val n = project.commandLog.size
        if (n == 0) return "Der Befehlsverlauf ist schon leer."
        project = project.copy(commandLog = emptyList())
        isEditsDialogOpen = false
        return "Befehlsverlauf geleert ($n Einträge) – das Video bleibt unverändert."
    }

    /** Übernimmt Variablen, Styles und Funktionen ins Projekt, damit sie mitgespeichert werden (ohne Undo-Schritt). */
    private fun syncProjectVariables() {
        val variables = scriptEnv.variables.mapValues { ScriptExpression.format(it.value) }
        val functions = scriptEnv.functions.mapValues { it.value.source }
        val styles = scriptEnv.styles.toMap()
        if (variables != project.variables || functions != project.functions || styles != project.styles) {
            project = project.copy(variables = variables, functions = functions, styles = styles)
        }
    }

    /** Schreibt globale Variablen, Styles und Funktionen (`global x = 5`, `global def …`) in den Projektspeicher. */
    fun persistGlobals() {
        val store = projectStore ?: return
        store.saveGlobalVariables(scriptEnv.globals.mapValues { ScriptExpression.format(it.value) })
        store.saveGlobalFunctions(scriptEnv.globalFunctions.mapValues { it.value.source })
        store.saveGlobalStyles(scriptEnv.globalStyles.toMap())
    }

    private fun executeCommandInternal(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ""

        // 1. Zuerst prüfen, ob es ein PocketScript-Ausdruck ist:
        //    z.B. `10-24,3 (8:15) 9 (16:18)`, `all (9:16)` oder `8-10 set caption: Pinker Honig.red`
        val scriptResult = PocketScriptParser.tryExecuteScript(trimmed, this)
        if (scriptResult != null) {
            statusBanner = scriptResult
            commandHistory.add(
                CommandLogEntry(
                    command = trimmed,
                    response = scriptResult,
                    isError = scriptResult.startsWith("⚠"),
                ),
            )
            return scriptResult
        }

        val tokens = trimmed.split(Regex("\\s+"))
        val verb = tokens.first().lowercase()
        val args = tokens.drop(1)

        val resultMessage: String
        var isError = false

        // Vorhandene Texte/Emojis ändern: `move text1 10%u`, `edit text1: Neu`, `size text1 150`, `texts`
        val overlayResult = OverlayCommands.tryExecute(verb, trimmed.drop(tokens.first().length), this)

        if (overlayResult != null) {
            resultMessage = overlayResult.first
            isError = overlayResult.second
        } else when (verb) {
            "pdf", "manual", "anleitung", "handbuch" -> {
                isPdfManualOpen = true
                resultMessage = "PocketScript PDF-Anleitung geöffnet."
            }

            "grade", "color", "colour" -> {
                val res = executeGradeCommand(args)
                resultMessage = res.first
                isError = res.second
            }

            "lut" -> {
                val res = executeLutCommand(args)
                resultMessage = res.first
                isError = res.second
            }

            "bg", "background", "hintergrund" -> {
                val res = executeBackgroundCommand(trimmed.drop(tokens.first().length).trim())
                resultMessage = res.first
                isError = res.second
            }

            "scopes", "scope" -> {
                when (args.firstOrNull()?.lowercase()) {
                    "on", "an", "ein", "true" -> showVideoScopes = true
                    "off", "aus", "false" -> showVideoScopes = false
                    else -> showVideoScopes = !showVideoScopes
                }
                resultMessage = if (showVideoScopes) "Live-Video-Scopes aktiviert." else "Live-Video-Scopes ausgeblendet."
            }

            "higgsfield", "hf" -> {
                isHiggsfieldDialogOpen = true
                resultMessage = "Higgsfield MCP-Dialog geöffnet."
            }

            "ssh", "remote" -> {
                isSshDialogOpen = true
                resultMessage = "SSH Remote-Render-Dialog geöffnet."
            }

            "ki", "prompt", "kiprompt" -> {
                val copy = onCopyToClipboard
                if (copy != null) {
                    copy(PocketScriptPdfManualGenerator.AI_CUTTING_PROMPT)
                    resultMessage = "🤖 KI-Schnitt-Prompt in Zwischenablage kopiert!"
                } else {
                    isPdfManualOpen = true
                    resultMessage = PocketScriptPdfManualGenerator.AI_CUTTING_PROMPT
                }
            }

            "save", "speichern", "sichern", "s" -> {
                if (args.firstOrNull()?.lowercase() in listOf("as", "als", "unter")) {
                    resultMessage = saveProjectAs(args.drop(1).joinToString(" "))
                } else {
                    resultMessage = saveCurrentProject(args.joinToString(" ").takeIf { it.isNotBlank() })
                }
                isError = resultMessage.startsWith("Speichern")
            }

            "saveas" -> {
                resultMessage = saveProjectAs(args.joinToString(" "))
            }

            "projects", "projekte", "project", "projekt" -> {
                refreshProjectList()
                isProjectsDialogOpen = true
                resultMessage = if (savedProjects.isEmpty()) {
                    "Noch keine gespeicherten Projekte. Tippe 'save <Name>' zum Speichern."
                } else {
                    "Projekte: " + savedProjects.mapIndexed { i, s -> "${i + 1}. ${s.title}" }.joinToString(" · ")
                }
            }

            "open", "load", "öffnen", "oeffnen", "laden" -> {
                val query = args.joinToString(" ").trim()
                if (query.isEmpty()) {
                    refreshProjectList()
                    isProjectsDialogOpen = true
                    resultMessage = "Projekte-Liste geöffnet."
                } else {
                    val found = findProject(query)
                    if (found == null) {
                        isError = true
                        resultMessage = "Kein Projekt '$query' gefunden. Tippe 'projects' für die Liste."
                    } else {
                        resultMessage = openProject(found.id)
                    }
                }
            }

            "new", "neu" -> {
                resultMessage = createNewProject(args.joinToString(" "))
            }

            "rename", "umbenennen" -> {
                val name = args.joinToString(" ").trim()
                if (name.isEmpty()) {
                    isError = true
                    resultMessage = "Syntax: rename <Neuer Projektname>"
                } else {
                    commitChange("Projekt umbenannt in '$name'") { it.copy(title = name) }
                    resultMessage = if (currentProjectId != null) saveCurrentProject() else "Projekt heißt jetzt '$name'."
                }
            }

            "export" -> {
                val exporter = onExportRequested
                if (exporter == null) {
                    isError = true
                    resultMessage = "Export ist hier nicht verfügbar."
                } else {
                    exporter()
                    resultMessage = if (exportProgress != null) "Video-Export läuft…" else (statusBanner ?: "Export gestartet…")
                }
            }

            "undo", "u", "zurück", "zurueck" -> {
                resultMessage = undo()
            }

            "redo", "r", "wiederholen" -> {
                resultMessage = redo()
            }

            "zoom", "z" -> {
                val raw = args.joinToString(" ").trim()
                val factor = PocketScriptParser.parseRelativeOrAbsoluteZoom(raw, currentTransform().zoom)
                if (factor == null) {
                    isError = true
                    resultMessage = "Syntax: zoom <0.1 - 5.0 | in | out | 1 -> 2>, z.B. 'zoom 1.8', 'zoom 0.5' oder 'zoom in'"
                } else {
                    setZoomAndPan(zoom = factor, clearTimedZoom = true)
                    resultMessage = "Zoom auf ${project.transform.zoom}x gesetzt."
                }
            }

            "pan", "move" -> {
                val x = args.getOrNull(0)?.replace(",", ".")?.toFloatOrNull()
                val y = args.getOrNull(1)?.replace(",", ".")?.toFloatOrNull()
                if (x == null || y == null) {
                    isError = true
                    resultMessage = "Syntax: pan <x -1..1> <y -1..1>, z.B. 'pan 0.2 -0.1'"
                } else {
                    setZoomAndPan(panX = x, panY = y)
                    resultMessage = "Bildausschnitt verschoben auf (${project.transform.panX}, ${project.transform.panY})."
                }
            }

            "crop", "format", "ratio" -> {
                val arg = args.firstOrNull()?.lowercase()
                if (arg == null) {
                    isError = true
                    resultMessage = "Syntax: crop <9:16 | 1:1 | 4:5 | 16:9 | insetProzent>, z.B. 'crop 1:1' oder 'crop 15'"
                } else {
                    val preset = AspectRatioPreset.entries.firstOrNull {
                        it.cliAlias.lowercase() == arg || it.label.lowercase().contains(arg)
                    }
                    val insetPercent = arg.replace("%", "").toFloatOrNull()
                    when {
                        preset != null -> {
                            setAspectRatio(preset)
                            resultMessage = "Seitenverhältnis auf ${preset.label} gesetzt."
                        }
                        insetPercent != null -> {
                            val margin = (insetPercent / 100f).coerceIn(0f, 0.4f)
                            setCropMargins(margin, margin, 1f - margin, 1f - margin)
                            resultMessage = "Bildränder um ${insetPercent.roundToInt()}% kleiner geschnitten."
                        }
                        else -> {
                            isError = true
                            resultMessage = "Unbekanntes Crop-Format '$arg'. Nutze 9:16, 1:1, 4:5, 16:9 oder Prozentzahl (z.B. crop 15)."
                        }
                    }
                }
            }

            "trim", "cut", "kürzen", "kuerzen" -> {
                val startMs = args.getOrNull(0)?.let { PocketScriptParser.resolveCutOrTime(it, this) }
                val endMs = args.getOrNull(1)?.let { PocketScriptParser.resolveCutOrTime(it, this) }
                if (startMs == null || endMs == null) {
                    isError = true
                    resultMessage = "Syntax: trim <Start> <Ende>, z.B. 'trim 1.5 10.0' oder 'trim 00:10.5 00:33.3'"
                } else {
                    setTrimRange(minOf(startMs, endMs), maxOf(startMs, endMs))
                    resultMessage = "Video gekürzt auf ${formatSec(project.trimStartMs)} bis ${formatSec(project.trimEndMs)}."
                }
            }

            "split" -> {
                splitAtPlayhead()
                resultMessage = "Clip am Playhead (${formatSec(playheadMs)}) geteilt."
            }

            "speed", "tempo" -> {
                val s = args.firstOrNull()?.replace(",", ".")?.toFloatOrNull()
                if (s == null) {
                    isError = true
                    resultMessage = "Syntax: speed <0.25 - 3.0>, z.B. 'speed 1.5'"
                } else {
                    setPlaybackSpeed(s)
                    resultMessage = "Abspielgeschwindigkeit auf ${project.playbackSpeed}x gesetzt."
                }
            }

            "filter", "fx" -> {
                val name = args.firstOrNull()
                if (name == null) {
                    isError = true
                    resultMessage = "Verfügbare Filter: ${VideoFilterPreset.entries.joinToString { it.id }}"
                } else {
                    val preset = VideoFilterPreset.fromNameOrId(name)
                    if (preset == null) {
                        isError = true
                        resultMessage = "Filter '$name' nicht gefunden. Verfügbar: ${VideoFilterPreset.entries.joinToString { it.id }}"
                    } else {
                        val intensity = args.getOrNull(1)?.replace(",", ".")?.toFloatOrNull() ?: 1.0f
                        setFilterPreset(preset, intensity)
                        resultMessage = "Filter '${preset.displayName}' aktiviert (Intensität ${(intensity * 100).roundToInt()}%)."
                    }
                }
            }

            "blur", "unschärfe", "unschaerfe" -> {
                val first = args.firstOrNull()?.lowercase()
                if (first == null || first == "off" || first == "aus" || first == "0") {
                    setBlur(mode = BlurMode.OFF)
                    resultMessage = "Blur deaktiviert."
                } else {
                    val numericRadius = first.replace(",", ".").toFloatOrNull()
                    if (numericRadius != null) {
                        val mode = if (project.blur.mode == BlurMode.OFF) BlurMode.BACKGROUND_BOKEH else project.blur.mode
                        setBlur(mode = mode, radiusPx = numericRadius)
                        resultMessage = "Blur (${mode.label}) auf Radius ${numericRadius.roundToInt()}px gesetzt."
                    } else {
                        val matchedMode = BlurMode.entries.firstOrNull {
                            it.id == first || it.label.lowercase().contains(first)
                        } ?: BlurMode.BACKGROUND_BOKEH
                        val radius = args.getOrNull(1)?.replace(",", ".")?.toFloatOrNull() ?: 18f
                        setBlur(mode = matchedMode, radiusPx = radius)
                        resultMessage = "Blur-Modus '${matchedMode.label}' mit Radius ${radius.roundToInt()}px aktiviert."
                    }
                }
            }

            "text", "title", "titel" -> {
                val content = args.joinToString(" ").trim()
                if (content.isEmpty()) {
                    isError = true
                    resultMessage = "Syntax: text <Dein Text>, z.B. 'text Abonnieren!'"
                } else {
                    addTextOverlay(content)
                    resultMessage = "Text-Overlay '$content' hinzugefügt."
                }
            }

            "emoji", "sticker" -> {
                val emoji = args.firstOrNull() ?: "🔥"
                addEmojiOverlay(emoji)
                resultMessage = "Emoji-Overlay $emoji hinzugefügt."
            }

            "caption", "sub", "untertitel" -> {
                val content = args.joinToString(" ").trim()
                if (content.isEmpty()) {
                    isError = true
                    resultMessage = "Syntax: caption <Untertitel-Text> oder 'autocaption'"
                } else {
                    addOrUpdateSubtitle(content)
                    resultMessage = "Untertitel bei ${formatSec(playheadMs)} eingefügt: \"$content\""
                }
            }

            "autocaption", "autocaptions", "transcribe" -> {
                val customSpeech = args.joinToString(" ").takeIf { it.isNotBlank() }
                generateAutoCaptions(customSpeech)
                resultMessage = "Auto-Captions für Pixel 9 generiert (${project.subtitles.size} Segmente)."
            }

            "font", "schrift" -> {
                val query = args.joinToString(" ").trim().lowercase()
                if (query.isEmpty()) {
                    isError = true
                    resultMessage = "Verfügbare Fonts: ${BuiltInFont.entries.joinToString { it.id }}"
                } else {
                    val custom = project.customFonts.firstOrNull {
                        it.id.lowercase().contains(query) || it.displayName.lowercase().contains(query)
                    }
                    val builtIn = BuiltInFont.entries.firstOrNull {
                        it.id.lowercase().contains(query) || it.displayName.lowercase().contains(query)
                    }
                    when {
                        custom != null -> {
                            selectFont(custom.id)
                            resultMessage = "Eigene Schriftart '${custom.displayName}' aktiviert."
                        }
                        builtIn != null -> {
                            selectFont(builtIn.id)
                            resultMessage = "Schriftart '${builtIn.displayName}' aktiviert."
                        }
                        else -> {
                            isError = true
                            resultMessage = "Schriftart '$query' nicht gefunden."
                        }
                    }
                }
            }

            "rotate", "drehen" -> {
                val deg = args.firstOrNull()?.toFloatOrNull() ?: 90f
                setRotation(project.transform.rotationDegrees + deg)
                resultMessage = "Video auf ${project.transform.rotationDegrees.roundToInt()}° gedreht."
            }

            "clear", "delete", "del", "remove", "lösche", "loesche", "entferne" -> {
                val target = args.joinToString(" ").trim()
                if (target.isEmpty() && verb == "clear") {
                    scriptEnv.clear()
                    lastTimelineEndMs = 0L
                    commitChange("Projekt zurückgesetzt") {
                        VideoProject(
                            title = project.title,
                            videoUri = project.videoUri,
                            sourceDurationMs = project.sourceDurationMs,
                            trimEndMs = project.sourceDurationMs,
                            customFonts = project.customFonts,
                            subtitles = if (project.videoUri != null) emptyList() else defaultDemoSubtitles(),
                            overlays = if (project.videoUri != null) emptyList() else defaultDemoOverlays(),
                        )
                    }
                    resultMessage = "Alle Effekte, Zoom und Schnitte auf Ausgangszustand zurückgesetzt."
                } else {
                    val (msg, err) = clearElements(target)
                    resultMessage = msg
                    isError = err
                }
            }

            "show", "zeig" -> {
                if (args.joinToString(" ").lowercase() in editsWords) {
                    resultMessage = showEdits()
                } else {
                    isError = true
                    resultMessage = "Syntax: show edits – zeigt alle Befehle, die dieses Projekt bisher geändert haben."
                }
            }

            "edits", "history", "verlauf" -> {
                resultMessage = showEdits()
            }

            "captions", "subs", "list" -> {
                val subs = project.subtitles.sortedBy { it.startMs }
                resultMessage = if (subs.isEmpty()) {
                    "Keine Untertitel vorhanden."
                } else {
                    subs.mapIndexed { i, sub -> "caption${i + 1}: \"${sub.text}\" (${formatSec(sub.startMs)}–${formatSec(sub.endMs)})" }
                        .joinToString(" · ")
                }
            }

            "reset" -> {
                scriptEnv.clear()
                lastTimelineEndMs = 0L
                commitChange("Projekt zurückgesetzt") {
                    VideoProject(
                        title = project.title,
                        videoUri = project.videoUri,
                        sourceDurationMs = project.sourceDurationMs,
                        trimEndMs = project.sourceDurationMs,
                        customFonts = project.customFonts,
                        subtitles = if (project.videoUri != null) emptyList() else defaultDemoSubtitles(),
                        overlays = if (project.videoUri != null) emptyList() else defaultDemoOverlays(),
                    )
                }
                resultMessage = "Alle Effekte, Zoom und Schnitte auf Ausgangszustand zurückgesetzt."
            }

            "demo", "vorführung", "vorfuehrung" -> {
                if (project.sourceDurationMs < PocketScriptDemo.MIN_DURATION_MS) {
                    isError = true
                    resultMessage = "Für die Demo braucht es ein Video mit mindestens ${PocketScriptDemo.MIN_DURATION_MS / 1000} Sekunden."
                } else {
                    executeCommand(PocketScriptDemo.script)
                    val failed = commandHistory.lastOrNull()?.isError == true
                    isError = failed
                    resultMessage = if (failed) {
                        commandHistory.last().response
                    } else {
                        "Demo fertig: ${formatSec(project.playableDurationMs)} mit ${project.subtitles.size} Untertiteln – abspielen oder 'export' tippen."
                    }
                }
            }
            "help", "?" -> {
                resultMessage = "PocketScript 3.0: demo · Easing & Motion: 0-3 zoom 0 -> 1 ease-out, 0-1,5 fade in, 4,8-5,1 flash, 5-6 shake, 0-8 kenburns, 2-6 pulse 120bpm, move text1 20 80 -> 80 20 ease · Zeitbereiche: last 5, end-3..end, cut1-cut2, 0-50%, +3 · Audio: mute, 2-5 volume 50%, 0-2 audio fade in · Stil: style hook = .gold.big.pop, .#FF5733, .karaoke · Programmieren: let/global/style, for/while/repeat, break/continue, def … return, Listen \$a[0], # Kommentare"
            }

            else -> {
                isError = true
                resultMessage = "Unbekannter Befehl '$verb'. Tippe 'help' für alle Befehle oder 'undo' zum Rückgängigmachen."
            }
        }

        statusBanner = resultMessage
        commandHistory.add(
            CommandLogEntry(
                command = trimmed,
                response = resultMessage,
                isError = isError,
            ),
        )
        return resultMessage
    }

    /**
     * Entfernt gezielt Elemente:
     * - `clear all captions` / `clear captions` → alle Untertitel
     * - `clear caption1` / `clear caption 2` → einzelner Untertitel (nach Startzeit nummeriert)
     * - `clear caption Hallo` → alle Untertitel, die "Hallo" enthalten
     * - analog `clear texts` / `clear text1`, `clear emojis` / `clear emoji2`, `clear overlays`
     * - `clear cuts` → alle Schnittmarken & herausgeschnittenen Bereiche
     * - `clear all` → alle Untertitel, Texte und Emojis
     */
    private fun clearElements(rawTarget: String): Pair<String, Boolean> {
        val target = rawTarget.trim().lowercase().removeSuffix(".")
        if (target.removePrefix("all ").removePrefix("alle ") in editsWords) return clearEdits() to false
        if (target == "all" || target == "alles" || target == "alle") {
            lastTimelineEndMs = 0L
            if (project.subtitles.isEmpty() && project.overlays.isEmpty()) {
                return "Keine Untertitel, Texte oder Emojis vorhanden." to false
            }
            val n = project.subtitles.size + project.overlays.size
            commitChange("Alle Untertitel, Texte & Emojis gelöscht") { it.copy(subtitles = emptyList(), overlays = emptyList()) }
            selectedOverlayId = null
            editingOverlayId = null
            return "$n Elemente gelöscht (alle Untertitel, Texte & Emojis)." to false
        }

        val m = Regex(
            """^(?:(?:all|alle)\s+(?:the\s+|die\s+)?)?(captions?|subs?|subtitles?|untertitel|texte?s?|titles?|titel|emojis?|stickers?|overlays?|cuts?|schnitte?|cutmarker)(?:[\s-]*overlays?\b)?\s*(.*)$""",
        ).matchEntire(target) ?: return "Was soll gelöscht werden? z.B. 'clear all captions', 'clear caption1', 'clear texts', 'clear emoji1', 'clear cuts'." to true

        val kindToken = m.groupValues[1]
        val rest = m.groupValues[2].trim()
        val isAll = rest.isEmpty() || rest == "all" || rest == "alle"
        val index = rest.toIntOrNull()

        when {
            kindToken.startsWith("cut") || kindToken.startsWith("schnitt") -> {
                if (project.cutMarkers.isEmpty() && project.removedRanges.isEmpty()) return "Keine Schnittmarken vorhanden." to false
                commitChange("Schnittmarken & herausgeschnittene Bereiche gelöscht") { it.copy(cutMarkers = emptyList(), removedRanges = emptyList()) }
                return "Alle Schnittmarken und herausgeschnittenen Bereiche entfernt (Trim-Anfang/-Ende bleiben – 'undo' oder Kürzen-Tab zum Ändern)." to false
            }

            kindToken.startsWith("cap") || kindToken.startsWith("sub") || kindToken == "untertitel" -> {
                val sorted = project.subtitles.sortedBy { it.startMs }
                if (sorted.isEmpty()) return "Keine Untertitel vorhanden." to false
                val toRemove = when {
                    isAll -> sorted
                    index != null -> listOfNotNull(sorted.getOrNull(index - 1))
                    else -> sorted.filter { it.text.lowercase().contains(rest) }
                }
                if (toRemove.isEmpty()) {
                    return (if (index != null) "caption$index gibt es nicht (es gibt ${sorted.size} Untertitel)." else "Kein Untertitel mit '$rest' gefunden.") to true
                }
                val ids = toRemove.map { it.id }.toSet()
                commitChange(if (isAll) "Alle Untertitel gelöscht" else "${toRemove.size} Untertitel gelöscht") { p ->
                    p.copy(subtitles = p.subtitles.filterNot { it.id in ids })
                }
                return when {
                    isAll -> "Alle ${toRemove.size} Untertitel gelöscht."
                    index != null -> "caption$index (\"${toRemove.first().text}\") gelöscht."
                    else -> "${toRemove.size} Untertitel mit '$rest' gelöscht."
                } to false
            }

            else -> {
                val kinds: Set<OverlayKind> = when {
                    kindToken.startsWith("emoji") || kindToken.startsWith("sticker") -> setOf(OverlayKind.EMOJI)
                    kindToken.startsWith("overlay") -> setOf(OverlayKind.TEXT, OverlayKind.EMOJI)
                    else -> setOf(OverlayKind.TEXT)
                }
                val label = when (kinds.size) {
                    2 -> "Overlays"
                    else -> if (OverlayKind.EMOJI in kinds) "Emojis" else "Texte"
                }
                val sorted = project.overlays.filter { it.kind in kinds }.sortedBy { it.startMs }
                if (sorted.isEmpty()) return "Keine $label vorhanden." to false
                val toRemove = when {
                    isAll -> sorted
                    index != null -> listOfNotNull(sorted.getOrNull(index - 1))
                    else -> sorted.filter { it.content.lowercase().contains(rest) }
                }
                if (toRemove.isEmpty()) {
                    return (if (index != null) "${kindToken.trimEnd('s')}$index gibt es nicht (es gibt ${sorted.size} $label)." else "Kein Element mit '$rest' gefunden.") to true
                }
                val ids = toRemove.map { it.id }.toSet()
                commitChange("${toRemove.size} $label gelöscht") { p -> p.copy(overlays = p.overlays.filterNot { it.id in ids }) }
                if (selectedOverlayId in ids) selectedOverlayId = project.overlays.firstOrNull()?.id
                if (editingOverlayId in ids) editingOverlayId = null
                return when {
                    isAll && toRemove.size > 1 -> "Alle ${toRemove.size} $label gelöscht."
                    toRemove.size == 1 -> "'${toRemove.first().content}' gelöscht."
                    else -> "${toRemove.size} $label gelöscht."
                } to false
            }
        }
    }

    /**
     * Berechnet das zum aktuellen [playheadMs] gültige Seitenverhältnis:
     * Falls ein zeitgebundener PocketScript-Span (wie `10-24,3 (8:15) 9 (16:18)`) aktiv ist,
     * hat dessen Format Vorrang; andernfalls gilt `project.aspectRatio`.
     */
    fun currentAspectFloat(atMs: Long = playheadMs): Float {
        val activeSpan = project.timedFormatSpans.lastOrNull { atMs in it.startMs..it.endMs && it.hasCustomRatio }
        return activeSpan?.aspectFloat ?: project.aspectRatio.aspectFloat
    }

    /**
     * Berechnet den zum aktuellen [playheadMs] gültigen [CropZoomState]:
     * Kombiniert den globalen `project.transform` mit etwaigen zeitgebundenen Kanten-Zuschnitten
     * (`u20%`, `crop bottom 20%`), Zooms und 2D/3D-Drehungen aus `timedFormatSpans`.
     */
    fun currentTransform(atMs: Long = playheadMs): CropZoomState = project.transformAt(atMs)

    /** Berechnet den zum Zeitpunkt [atMs] aktiven Farbfilter (global oder zeitgebunden). */
    fun currentFilter(atMs: Long = playheadMs): FilterConfig = project.filterAt(atMs)

    /** Berechnet die zum Zeitpunkt [atMs] aktive Unschärfe (global oder zeitgebunden). */
    fun currentBlur(atMs: Long = playheadMs): BlurConfig = project.blurAt(atMs)

    fun currentFormatLabel(atMs: Long = playheadMs): String {
        val activeSpan = project.timedFormatSpans.lastOrNull { atMs in it.startMs..it.endMs && it.hasCustomRatio }
        val baseRatio = activeSpan?.label ?: project.aspectRatio.cliAlias
        val edgeSummary = currentTransform(atMs).activeEdgeCropSummary()
        return if (edgeSummary.isEmpty()) baseRatio else "$baseRatio · $edgeSummary"
    }

    /** Verarbeitet `grade ...` Befehle (FilmCraft Color Grading). */
    internal fun executeGradeCommand(args: List<String>): Pair<String, Boolean> {
        if (args.isEmpty()) {
            return "Syntax: grade exposure +0,5 contrast +0,2 temp +0,3 tint -0,1 shadows +0,4 highlights -0,3 sat +0,2 vibrance +0,3 vignette 0,25 | lift r g b | gamma r g b | gain r g b | reset" to true
        }
        val first = args.first().lowercase()
        if (first in listOf("reset", "off", "clear", "zurück")) {
            resetColorGrade()
            return "Color Grading auf neutral zurückgesetzt." to false
        }
        val updated = parseColorGradeTokens(args, project.colorGrade)
            ?: return "Ungültige grade-Parameter '${args.joinToString(" ")}'. Beispiel: grade exposure +0,5 temp +0,3 sat +0,2" to true
        commitChange("Color Grading (Befehl)") { p -> p.copy(colorGrade = updated) }
        return "Color Grading aktualisiert." to false
    }

    /** Verarbeitet `lut <id|pfad|off> [intensität%]`. */
    internal fun executeLutCommand(args: List<String>): Pair<String, Boolean> {
        val raw = args.firstOrNull()?.trim()
            ?: return "Verfügbare LUTs: ${BuiltInLut.entries.joinToString(", ") { it.id }} oder Pfad zur .cube-Datei" to true
        if (raw.lowercase() in listOf("off", "none", "aus", "reset")) {
            setLut(null)
            return "LUT deaktiviert." to false
        }
        val intensity = args.getOrNull(1)?.let { tok ->
            val clean = tok.replace("%", "").replace(",", ".")
            val num = clean.toFloatOrNull()
            if (num != null) {
                if (tok.contains("%") || num > 1.0f) (num / 100f).coerceIn(0f, 1f) else num.coerceIn(0f, 1f)
            } else null
        } ?: project.colorGrade.lutIntensity

        val builtIn = BuiltInLut.fromIdOrName(raw)
        if (builtIn != null) {
            setLut(builtIn.id, intensity)
            return "LUT '${builtIn.displayName}' (${(intensity * 100).roundToInt()}%) aktiviert." to false
        }
        val custom = project.customLuts.firstOrNull {
            it.id.equals(raw, ignoreCase = true) || it.displayName.equals(raw, ignoreCase = true)
        }
        if (custom != null) {
            setLut(custom.id, intensity)
            return "LUT '${custom.displayName}' (${(intensity * 100).roundToInt()}%) aktiviert." to false
        }
        val f = java.io.File(raw.trim('"', '\''))
        if (f.isFile && f.extension.equals("cube", ignoreCase = true)) {
            val entry = registerCustomLut(f.nameWithoutExtension, f.absolutePath)
            if (intensity < 0.999f) setLut(entry.id, intensity)
            return ".cube LUT '${entry.displayName}' geladen (${(intensity * 100).roundToInt()}%)." to false
        }
        return "LUT '$raw' nicht gefunden. Nutze: ${BuiltInLut.entries.joinToString(", ") { it.id }} oder Pfad zu .cube" to true
    }

    /** Verarbeitet `bg ...` Befehle für hybriden Hintergrund-Austausch. */
    internal fun executeBackgroundCommand(rawArgs: String): Pair<String, Boolean> {
        val trimmed = rawArgs.trim()
        if (trimmed.isEmpty()) {
            return "Syntax: bg off | subject | person | studio | chroma [#00FF00] [sim 0,28] [smooth 0,12] [spill 0,35] | image <pfad> | video <pfad> | color <#hex> | blur <px> | feather <0..1> | threshold <0..1> | maxsize <360..1440> | point +x,y / -x,y | points clear" to true
        }
        val tokens = trimmed.split(Regex("\\s+"))
        var cfg = project.background
        var i = 0
        var changed = false
        while (i < tokens.size) {
            val tok = tokens[i].lowercase()
            when (tok) {
                "off", "aus", "none", "reset" -> {
                    cfg = cfg.copy(mode = BackgroundMode.OFF); changed = true; i++
                }
                "ai", "subject", "motiv", "guitar" -> {
                    cfg = cfg.copy(mode = BackgroundMode.AI_SUBJECT); changed = true; i++
                }
                "person", "selfie" -> {
                    cfg = cfg.copy(mode = BackgroundMode.AI_PERSON); changed = true; i++
                }
                "studio", "matanyone" -> {
                    cfg = cfg.copy(mode = BackgroundMode.AI_STUDIO); changed = true; i++
                }
                "maxsize" -> {
                    val v = tokens.getOrNull(i + 1)?.toIntOrNull()
                        ?: return "Nach 'maxsize' fehlt eine Auflösung in Pixeln (360..1440, z.B. 720)." to true
                    cfg = cfg.copy(studioMaxSize = v.coerceIn(360, 1440)); changed = true; i += 2
                }
                "point" -> {
                    val rawPt = tokens.getOrNull(i + 1)
                        ?: return "Nach 'point' fehlen normierte Koordinaten (z.B. +0,45,0,60 oder -0,80,0,50)." to true
                    val positive = !rawPt.startsWith("-")
                    val coords = rawPt.removePrefix("+").removePrefix("-").split(",")
                    // Komma-Dezimaltrenner wie "+0,45,0,60" sauber als 2 oder 4 Teile parsen
                    val (px, py) = when (coords.size) {
                        2 -> (coords[0].toFloatOrNull() ?: return "Ungültiger X-Wert in '$rawPt'." to true) to
                            (coords[1].toFloatOrNull() ?: return "Ungültiger Y-Wert in '$rawPt'." to true)
                        4 -> ("${coords[0]}.${coords[1]}".toFloatOrNull() ?: return "Ungültiger X-Wert in '$rawPt'." to true) to
                            ("${coords[2]}.${coords[3]}".toFloatOrNull() ?: return "Ungültiger Y-Wert in '$rawPt'." to true)
                        else -> return "Ungültiges Punktformat '$rawPt' (erwartet: +0,45,0,60 oder +0.45,0.60)." to true
                    }
                    cfg = cfg.copy(
                        mode = if (cfg.mode == BackgroundMode.OFF) BackgroundMode.AI_STUDIO else cfg.mode,
                        studioPoints = cfg.studioPoints + StudioMaskPoint(px.coerceIn(0f, 1f), py.coerceIn(0f, 1f), positive),
                    )
                    changed = true; i += 2
                }
                "points" -> {
                    val action = tokens.getOrNull(i + 1)?.lowercase()
                    if (action == "clear" || action == "reset") {
                        cfg = cfg.copy(studioPoints = emptyList()); changed = true; i += 2
                    } else {
                        return "Syntax: bg points clear" to true
                    }
                }
                "chroma", "chromakey", "greenscreen", "bluescreen" -> {
                    val defaultKey = if (tok == "bluescreen") 0xFF0000FFL else 0xFF00FF00L
                    cfg = cfg.copy(mode = BackgroundMode.CHROMA_KEY, chromaColorArgb = defaultKey)
                    val nextHex = tokens.getOrNull(i + 1)?.let(::parseHexArgb)
                    if (nextHex != null) {
                        cfg = cfg.copy(chromaColorArgb = nextHex)
                        i += 2
                    } else {
                        i++
                    }
                    changed = true
                }
                "sim", "similarity" -> {
                    val v = tokens.getOrNull(i + 1)?.replace(",", ".")?.toFloatOrNull()
                        ?: return "Nach 'sim' fehlt eine Zahl (z.B. 0,28)." to true
                    cfg = cfg.copy(chromaSimilarity = v.coerceIn(0.02f, 0.9f)); changed = true; i += 2
                }
                "smooth", "smoothness" -> {
                    val v = tokens.getOrNull(i + 1)?.replace(",", ".")?.toFloatOrNull()
                        ?: return "Nach 'smooth' fehlt eine Zahl (z.B. 0,12)." to true
                    cfg = cfg.copy(chromaSmoothness = v.coerceIn(0.01f, 0.5f)); changed = true; i += 2
                }
                "spill", "despill" -> {
                    val v = tokens.getOrNull(i + 1)?.replace(",", ".")?.toFloatOrNull()
                        ?: return "Nach 'spill' fehlt eine Zahl (0..1)." to true
                    cfg = cfg.copy(chromaSpill = v.coerceIn(0f, 1f)); changed = true; i += 2
                }
                "threshold", "schwelle" -> {
                    val v = tokens.getOrNull(i + 1)?.replace(",", ".")?.toFloatOrNull()
                        ?: return "Nach 'threshold' fehlt eine Zahl (0..1)." to true
                    cfg = cfg.copy(maskThreshold = v.coerceIn(0.05f, 0.95f)); changed = true; i += 2
                }
                "feather", "weich" -> {
                    val v = tokens.getOrNull(i + 1)?.replace(",", ".")?.toFloatOrNull()
                        ?: return "Nach 'feather' fehlt eine Zahl (0..1)." to true
                    cfg = cfg.copy(edgeFeather = v.coerceIn(0f, 1f)); changed = true; i += 2
                }
                "blur", "bokeh" -> {
                    val nextNum = tokens.getOrNull(i + 1)?.replace(",", ".")?.toFloatOrNull()
                    if (nextNum != null) {
                        cfg = cfg.copy(bgBlurPx = nextNum.coerceIn(0f, 40f), fillType = if (tok == "bokeh") BackgroundFillType.BLUR_ORIGINAL else cfg.fillType)
                        i += 2
                    } else {
                        cfg = cfg.copy(
                            mode = if (cfg.mode == BackgroundMode.OFF) BackgroundMode.AI_SUBJECT else cfg.mode,
                            fillType = BackgroundFillType.BLUR_ORIGINAL,
                            bgBlurPx = cfg.bgBlurPx.coerceAtLeast(16f),
                        )
                        i++
                    }
                    changed = true
                }
                "color", "farbe" -> {
                    val hex = tokens.getOrNull(i + 1)?.let(::parseHexArgb)
                        ?: return "Nach 'color' fehlt ein Hex-Farbwert (z.B. #0A1020)." to true
                    cfg = cfg.copy(
                        mode = if (cfg.mode == BackgroundMode.OFF) BackgroundMode.AI_SUBJECT else cfg.mode,
                        fillType = BackgroundFillType.SOLID_COLOR,
                        colorArgb = hex,
                    )
                    changed = true; i += 2
                }
                "image", "bild" -> {
                    val path = trimmed.substringAfter(tokens[i]).trim().trim('"', '\'')
                    if (path.isEmpty()) return "Nach 'image' fehlt ein Dateipfad." to true
                    cfg = cfg.copy(
                        mode = if (cfg.mode == BackgroundMode.OFF) BackgroundMode.AI_SUBJECT else cfg.mode,
                        fillType = BackgroundFillType.IMAGE,
                        imagePath = path,
                    )
                    changed = true
                    break
                }
                "video" -> {
                    val path = trimmed.substringAfter(tokens[i]).trim().trim('"', '\'')
                    if (path.isEmpty()) return "Nach 'video' fehlt ein Dateipfad." to true
                    cfg = cfg.copy(
                        mode = if (cfg.mode == BackgroundMode.OFF) BackgroundMode.AI_SUBJECT else cfg.mode,
                        fillType = BackgroundFillType.VIDEO,
                        videoPath = path,
                    )
                    changed = true
                    break
                }
                else -> return "Unbekanntes bg-Argument '${tokens[i]}'." to true
            }
        }
        if (!changed) return "Keine Änderung." to true
        commitChange("Hintergrund: ${cfg.mode.label}") { p -> p.copy(background = cfg) }
        return "Hintergrund gesetzt: ${cfg.mode.label} · ${cfg.fillType.label}" to false
    }

    private fun parseHexArgb(raw: String): Long? {
        val clean = raw.trim().removePrefix("#")
        return when (clean.length) {
            6 -> clean.toLongOrNull(16)?.or(0xFF000000L)
            8 -> clean.toLongOrNull(16)
            else -> null
        }
    }

    companion object {
        /** Parst `grade`-Parameter (`exposure +0,5 temp +0,3 lift 0.1 0 -0.1 ...`). */
        fun parseColorGradeTokens(tokens: List<String>, base: ColorGradeConfig): ColorGradeConfig? {
            var g = base
            var i = 0
            var any = false
            while (i < tokens.size) {
                val key = tokens[i].lowercase()
                fun readF(offset: Int = 1): Float? =
                    tokens.getOrNull(i + offset)?.replace(",", ".")?.replace("+", "")?.toFloatOrNull()
                when (key) {
                    "exposure", "exp", "belichtung" -> { val v = readF() ?: return null; g = g.copy(exposure = v.coerceIn(-2f, 2f)); i += 2; any = true }
                    "contrast", "kontrast" -> { val v = readF() ?: return null; g = g.copy(contrast = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "highlights", "lichter" -> { val v = readF() ?: return null; g = g.copy(highlights = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "shadows", "schatten" -> { val v = readF() ?: return null; g = g.copy(shadows = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "whites", "weiss", "weiß" -> { val v = readF() ?: return null; g = g.copy(whites = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "blacks", "schwarz" -> { val v = readF() ?: return null; g = g.copy(blacks = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "temp", "temperature", "wärme", "waerme" -> { val v = readF() ?: return null; g = g.copy(temperature = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "tint", "tönung", "toenung" -> { val v = readF() ?: return null; g = g.copy(tint = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "sat", "saturation", "sättigung", "saettigung" -> { val v = readF() ?: return null; g = g.copy(saturation = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "vib", "vibrance", "dynamik" -> { val v = readF() ?: return null; g = g.copy(vibrance = v.coerceIn(-1f, 1f)); i += 2; any = true }
                    "vignette", "vig" -> { val v = readF() ?: return null; g = g.copy(vignette = v.coerceIn(0f, 1f)); i += 2; any = true }
                    "lift" -> {
                        val r = readF(1) ?: return null; val gr = readF(2) ?: return null; val b = readF(3) ?: return null
                        g = g.copy(liftR = r.coerceIn(-0.5f, 0.5f), liftG = gr.coerceIn(-0.5f, 0.5f), liftB = b.coerceIn(-0.5f, 0.5f))
                        i += 4; any = true
                    }
                    "gamma" -> {
                        val r = readF(1) ?: return null; val gr = readF(2) ?: return null; val b = readF(3) ?: return null
                        g = g.copy(gammaR = r.coerceIn(-0.5f, 0.5f), gammaG = gr.coerceIn(-0.5f, 0.5f), gammaB = b.coerceIn(-0.5f, 0.5f))
                        i += 4; any = true
                    }
                    "gain" -> {
                        val r = readF(1) ?: return null; val gr = readF(2) ?: return null; val b = readF(3) ?: return null
                        g = g.copy(gainR = r.coerceIn(-0.5f, 0.5f), gainG = gr.coerceIn(-0.5f, 0.5f), gainB = b.coerceIn(-0.5f, 0.5f))
                        i += 4; any = true
                    }
                    else -> return null
                }
            }
            return if (any) g else null
        }

        /** So viele Einträge behält der Befehlsverlauf eines Projekts höchstens (älteste fallen weg). */
        const val MAX_COMMAND_LOG = 500

        private val editsWords = setOf("edits", "history", "verlauf", "commands", "befehle")

        /** Stellt sicher, dass alle Zeitwerte innerhalb der Videolänge [durationMs] liegen. */
        internal fun VideoProject.clampedToDuration(durationMs: Long): VideoProject {
            val d = durationMs.coerceAtLeast(500L)
            val start = trimStartMs.coerceIn(0L, (d - 500L).coerceAtLeast(0L))
            val end = trimEndMs.coerceIn((start + 500L).coerceAtMost(d), d)
            return copy(
                sourceDurationMs = d,
                trimStartMs = start,
                trimEndMs = end,
                removedRanges = removedRanges
                    .map { it.copy(startMs = it.startMs.coerceIn(0L, d), endMs = it.endMs.coerceIn(0L, d)) }
                    .filter { it.endMs > it.startMs },
            )
        }

        fun formatSec(ms: Long): String {
            val totalTenths = (ms / 100L).coerceAtLeast(0L)
            val secs = totalTenths / 10
            val tenths = totalTenths % 10
            return "${secs}.${tenths}s"
        }

        fun formatTimecode(ms: Long): String {
            val totalTenths = (ms / 100L).coerceAtLeast(0L)
            val totalSeconds = totalTenths / 10L
            val tenths = totalTenths % 10L
            val mins = totalSeconds / 60L
            val secs = totalSeconds % 60L
            return "%02d:%02d.%d".format(mins, secs, tenths)
        }
    }
}
