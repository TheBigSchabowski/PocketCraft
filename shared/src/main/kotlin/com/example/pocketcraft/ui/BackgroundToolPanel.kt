package com.example.pocketcraft.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.model.BackgroundFillType
import com.example.pocketcraft.model.BackgroundMode
import kotlin.math.roundToInt

/**
 * Werkzeug-Panel für den hybriden Hintergrund-Austausch (z.B. Gitarristen vor Sternenhimmel,
 * Bühne oder Higgsfield-Hintergrundbild/-video):
 * - Modi: Aus, KI Motiv (Person + Gitarre), KI Person (Selfie), Chroma-Key (Green-/Bluescreen)
 * - Füllung: Bild, Video, Vollfarbe, Hintergrund-Bokeh
 * - Direkter Absprung zu Higgsfield MCP (Hintergrund generieren) & SSH Remote Render
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackgroundToolPanel(
    engine: ProjectEngine,
    onPickBackgroundImage: () -> Unit,
    onPickBackgroundVideo: () -> Unit,
) {
    val bg = engine.project.background

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Freistellung (Motiv behalten)",
            color = Color(0xFFE2E8F0),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BackgroundMode.entries.forEach { mode ->
                SmallActionChip(
                    label = when (mode) {
                        BackgroundMode.OFF -> "Aus"
                        BackgroundMode.AI_SUBJECT -> "🎸 KI Motiv"
                        BackgroundMode.AI_PERSON -> "🧑 KI Person"
                        BackgroundMode.AI_STUDIO -> "🎬 Studio (MatAnyone)"
                        BackgroundMode.CHROMA_KEY -> "🟩 Chroma-Key"
                    },
                    active = bg.mode == mode,
                    onClick = { engine.updateBackground("Hintergrund: ${mode.label}") { it.copy(mode = mode) } },
                )
            }
        }

        if (bg.mode != BackgroundMode.OFF) {
            if (bg.mode == BackgroundMode.AI_STUDIO) {
                Text(
                    text = "Mac/PC/SSH nutzt SAM 2.1 + MatAnyone; Handy-Vorschau nutzt KI Motiv.",
                    color = Color(0xFF94A3B8),
                    fontSize = 10.5.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SmallActionChip(
                        label = "720p schnell",
                        active = bg.studioMaxSize <= 720,
                        onClick = { engine.updateBackground("Studio: 720p") { it.copy(studioMaxSize = 720) } },
                    )
                    SmallActionChip(
                        label = "1080p nativ",
                        active = bg.studioMaxSize > 720,
                        onClick = { engine.updateBackground("Studio: 1080p") { it.copy(studioMaxSize = 1080) } },
                    )
                    SmallActionChip(
                        label = "🖥️ Auf Mac/PC via SSH rendern",
                        active = false,
                        onClick = { engine.isSshDialogOpen = true },
                    )
                }
            }

            Text(
                text = "Ersatz-Hintergrund",
                color = Color(0xFFE2E8F0),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BackgroundFillType.entries.forEach { fill ->
                    SmallActionChip(
                        label = when (fill) {
                            BackgroundFillType.IMAGE -> "🖼️ Bild"
                            BackgroundFillType.VIDEO -> "🎞️ Video"
                            BackgroundFillType.SOLID_COLOR -> "🎨 Farbe"
                            BackgroundFillType.BLUR_ORIGINAL -> "🌫️ Bokeh"
                        },
                        active = bg.fillType == fill,
                        onClick = { engine.updateBackground("Hintergrund-Typ: ${fill.label}") { it.copy(fillType = fill) } },
                    )
                }
            }

            // Aktions-Zeile für Medienwahl + Higgsfield
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SmallActionChip(
                    label = "📂 Bild wählen",
                    active = bg.fillType == BackgroundFillType.IMAGE && !bg.imagePath.isNullOrBlank(),
                    onClick = onPickBackgroundImage,
                )
                SmallActionChip(
                    label = "🎞️ Video wählen",
                    active = bg.fillType == BackgroundFillType.VIDEO && !bg.videoPath.isNullOrBlank(),
                    onClick = onPickBackgroundVideo,
                )
                SmallActionChip(
                    label = "✨ Higgsfield AI",
                    active = false,
                    onClick = { engine.isHiggsfieldDialogOpen = true },
                )
            }

            // Dateiname anzeigen, falls gewählt
            val activeAsset = when (bg.fillType) {
                BackgroundFillType.IMAGE -> bg.imagePath
                BackgroundFillType.VIDEO -> bg.videoPath
                else -> null
            }
            if (!activeAsset.isNullOrBlank()) {
                Text(
                    text = "Aktiv: ${activeAsset.substringAfterLast('/').substringAfterLast('\\')}",
                    color = Color(0xFF80DEEA),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (bg.fillType == BackgroundFillType.SOLID_COLOR) {
                val swatches = listOf(
                    0xFF0A0F1EL, 0xFF1A103CL, 0xFF072B24L, 0xFF3A0E18L,
                    0xFF000000L, 0xFF1E3A8AL, 0xFFF59E0BL, 0xFFFFFFFFL,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    swatches.forEach { argb ->
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Color(argb))
                                .border(
                                    width = if (bg.colorArgb == argb) 2.dp else 1.dp,
                                    color = if (bg.colorArgb == argb) Color(0xFF00E5FF) else Color(0xFF475569),
                                    shape = CircleShape,
                                )
                                .clickable { engine.updateBackground("Hintergrundfarbe") { it.copy(colorArgb = argb) } },
                        )
                    }
                }
            }

            // Spezifische Regler je nach Freistellungs-Modus
            if (bg.mode == BackgroundMode.CHROMA_KEY) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Key-Farbe:", color = Color(0xFF94A3B8), fontSize = 11.sp)
                    SmallActionChip("Grün", bg.chromaColorArgb == 0xFF00FF00L) {
                        engine.updateBackground("Chroma Grün") { it.copy(chromaColorArgb = 0xFF00FF00L) }
                    }
                    SmallActionChip("Blau", bg.chromaColorArgb == 0xFF0044FFL || bg.chromaColorArgb == 0xFF0000FFL) {
                        engine.updateBackground("Chroma Blau") { it.copy(chromaColorArgb = 0xFF0044FFL) }
                    }
                    SmallActionChip("Magenta", bg.chromaColorArgb == 0xFFFF00FFL) {
                        engine.updateBackground("Chroma Magenta") { it.copy(chromaColorArgb = 0xFFFF00FFL) }
                    }
                }
                CompactSliderRow(
                    label = "Ähnlichkeit (${(bg.chromaSimilarity * 100).roundToInt()}%)",
                    value = bg.chromaSimilarity,
                    valueRange = 0.05f..0.65f,
                    onValueChange = { engine.updateBackground { c -> c.copy(chromaSimilarity = it) } },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Glättung (${(bg.chromaSmoothness * 100).roundToInt()}%)",
                            value = bg.chromaSmoothness,
                            valueRange = 0.01f..0.35f,
                            onValueChange = { engine.updateBackground { c -> c.copy(chromaSmoothness = it) } },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Despill (${(bg.chromaSpill * 100).roundToInt()}%)",
                            value = bg.chromaSpill,
                            valueRange = 0f..1f,
                            onValueChange = { engine.updateBackground { c -> c.copy(chromaSpill = it) } },
                        )
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "KI-Schwelle (${(bg.maskThreshold * 100).roundToInt()}%)",
                            value = bg.maskThreshold,
                            valueRange = 0.1f..0.9f,
                            onValueChange = { engine.updateBackground { c -> c.copy(maskThreshold = it) } },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Kante weich (${(bg.edgeFeather * 100).roundToInt()}%)",
                            value = bg.edgeFeather,
                            valueRange = 0f..1f,
                            onValueChange = { engine.updateBackground { c -> c.copy(edgeFeather = it) } },
                        )
                    }
                }
            }

            CompactSliderRow(
                label = "Hintergrund-Blur (${bg.bgBlurPx.roundToInt()} px)",
                value = bg.bgBlurPx,
                valueRange = 0f..36f,
                onValueChange = { engine.updateBackground { c -> c.copy(bgBlurPx = it) } },
            )
        }
    }
}
