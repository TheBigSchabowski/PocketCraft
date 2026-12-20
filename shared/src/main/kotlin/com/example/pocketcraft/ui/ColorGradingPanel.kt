package com.example.pocketcraft.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.pocketcraft.engine.ProjectEngine
import com.example.pocketcraft.engine.VideoScopeData
import com.example.pocketcraft.model.BuiltInLut
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private enum class GradeSubTab(val label: String) {
    BASIC("Basis"),
    WHEELS("Farbräder"),
    LUTS("LUTs"),
    SCOPES("Scopes"),
}

/**
 * FilmCraft-inspiriertes Color-Grading-Panel für PocketCraft:
 * - Basis-Korrekturen (Exposure, Contrast, Highlights, Shadows, Whites, Blacks, Temp, Tint, Sat, Vibrance, Vignette)
 * - 3 interaktive Color Wheels (Lift / Schatten, Gamma / Mitten, Gain / Lichter)
 * - Eingebaute Film-LUTs & `.cube` 3D-LUT-Import samt Intensitätsregler
 * - Live-Video-Scopes (RGB-Histogramm & Luma-Waveform)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorGradingPanel(
    engine: ProjectEngine,
    onPickLutFile: () -> Unit,
) {
    var subTab by remember { mutableStateOf(GradeSubTab.BASIC) }
    val g = engine.project.colorGrade

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Kompakte Unter-Navigation
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GradeSubTab.entries.forEach { tab ->
                SmallActionChip(
                    label = tab.label,
                    active = subTab == tab,
                    onClick = { subTab = tab },
                )
            }
            SmallActionChip(
                label = "↺ Reset",
                active = false,
                onClick = { engine.resetColorGrade() },
            )
        }

        when (subTab) {
            GradeSubTab.BASIC -> {
                CompactSliderRow(
                    label = "Belichtung (${formatSigned(g.exposure)} EV)",
                    value = g.exposure,
                    valueRange = -2f..2f,
                    onValueChange = { engine.updateColorGrade { c -> c.copy(exposure = it) } },
                )
                CompactSliderRow(
                    label = "Kontrast (${formatPct(g.contrast)})",
                    value = g.contrast,
                    valueRange = -1f..1f,
                    onValueChange = { engine.updateColorGrade { c -> c.copy(contrast = it) } },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Lichter (${formatPct(g.highlights)})",
                            value = g.highlights,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(highlights = it) } },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Schatten (${formatPct(g.shadows)})",
                            value = g.shadows,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(shadows = it) } },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Weiß (${formatPct(g.whites)})",
                            value = g.whites,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(whites = it) } },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Schwarz (${formatPct(g.blacks)})",
                            value = g.blacks,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(blacks = it) } },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Temp (${formatPct(g.temperature)})",
                            value = g.temperature,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(temperature = it) } },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Tönung (${formatPct(g.tint)})",
                            value = g.tint,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(tint = it) } },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Sättigung (${formatPct(g.saturation)})",
                            value = g.saturation,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(saturation = it) } },
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        CompactSliderRow(
                            label = "Dynamik (${formatPct(g.vibrance)})",
                            value = g.vibrance,
                            valueRange = -1f..1f,
                            onValueChange = { engine.updateColorGrade { c -> c.copy(vibrance = it) } },
                        )
                    }
                }
                CompactSliderRow(
                    label = "Vignette (${(g.vignette * 100).roundToInt()}%)",
                    value = g.vignette,
                    valueRange = 0f..1f,
                    onValueChange = { engine.updateColorGrade { c -> c.copy(vignette = it) } },
                )
            }

            GradeSubTab.WHEELS -> {
                Text(
                    text = "Tippe & ziehe in einem Farbrad (Doppeltipp = Neutral)",
                    color = Color(0xFF94A3B8),
                    fontSize = 10.5.sp,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    ColorWheelControl(
                        label = "Lift (Schatten)",
                        r = g.liftR, g = g.liftG, b = g.liftB,
                        onChange = { r, gr, b ->
                            engine.updateColorGrade("Lift angepasst", coalesceKey = "wheel_lift") {
                                it.copy(liftR = r, liftG = gr, liftB = b)
                            }
                        },
                    )
                    ColorWheelControl(
                        label = "Gamma (Mitten)",
                        r = g.gammaR, g = g.gammaG, b = g.gammaB,
                        onChange = { r, gr, b ->
                            engine.updateColorGrade("Gamma angepasst", coalesceKey = "wheel_gamma") {
                                it.copy(gammaR = r, gammaG = gr, gammaB = b)
                            }
                        },
                    )
                    ColorWheelControl(
                        label = "Gain (Lichter)",
                        r = g.gainR, g = g.gainG, b = g.gainB,
                        onChange = { r, gr, b ->
                            engine.updateColorGrade("Gain angepasst", coalesceKey = "wheel_gain") {
                                it.copy(gainR = r, gainG = gr, gainB = b)
                            }
                        },
                    )
                }
            }

            GradeSubTab.LUTS -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "3D-LUTs (Film & Kino)",
                        color = Color(0xFFE2E8F0),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    SmallActionChip(
                        label = "➕ .cube laden",
                        active = true,
                        onClick = onPickLutFile,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    engine.project.customLuts.forEach { custom ->
                        SmallActionChip(
                            label = "★ ${custom.displayName}",
                            active = g.lutId == custom.id,
                            onClick = { engine.setLut(custom.id) },
                        )
                    }
                    BuiltInLut.entries.forEach { lut ->
                        val active = (g.lutId == null && lut == BuiltInLut.NONE) || g.lutId == lut.id
                        SmallActionChip(
                            label = lut.displayName,
                            active = active,
                            onClick = { engine.setLut(lut.id) },
                        )
                    }
                }
                CompactSliderRow(
                    label = "LUT-Intensität (${(g.lutIntensity * 100).roundToInt()}%)",
                    value = g.lutIntensity,
                    valueRange = 0f..1f,
                    onValueChange = { engine.updateColorGrade("LUT-Stärke") { c -> c.copy(lutIntensity = it) } },
                )
            }

            GradeSubTab.SCOPES -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Live Video-Scopes",
                        color = Color(0xFFE2E8F0),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    SmallActionChip(
                        label = if (engine.showVideoScopes) "● Overlay aktiv" else "Overlay zeigen",
                        active = engine.showVideoScopes,
                        onClick = { engine.showVideoScopes = !engine.showVideoScopes },
                    )
                }
                val scopes = engine.latestScopes
                if (scopes != null) {
                    VideoScopesCanvas(scopes = scopes, modifier = Modifier.fillMaxWidth().height(92.dp))
                } else {
                    Text(
                        text = "Aktiviere das Overlay (und lade ein Video), um RGB-Histogramm und Luma-Waveform live zu sehen.",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

/**
 * Interaktives RGB-Farbrad (Lift / Gamma / Gain) mit sofortiger Berührungs-/Maussteuerung.
 * Rechnet (dx, dy) im Einheitskreis in einen ausbalancierten RGB-Offset um (Summe ≈ 0).
 */
@Composable
private fun ColorWheelControl(
    label: String,
    r: Float,
    g: Float,
    b: Float,
    onChange: (Float, Float, Float) -> Unit,
) {
    // Aus (r, g, b) wieder den Griffpunkt im Farbkreis berechnen
    val px = ((r - 0.5f * g - 0.5f * b) / 0.5f).coerceIn(-1f, 1f)
    val py = (((0.866f * g - 0.866f * b)) / 0.5f).coerceIn(-1f, 1f)

    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(36.dp))
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { onChange(0f, 0f, 0f) })
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val rad = (minOf(size.width, size.height) / 2f).coerceAtLeast(1f)
                        var nx = (change.position.x - cx) / rad
                        var ny = (change.position.y - cy) / rad
                        val dist = hypot(nx, ny)
                        if (dist > 1f) {
                            nx /= dist
                            ny /= dist
                        }
                        val strength = 0.45f
                        val nr = (nx * strength).coerceIn(-0.5f, 0.5f)
                        val ng = ((-0.5f * nx + 0.866f * ny) * strength).coerceIn(-0.5f, 0.5f)
                        val nb = ((-0.5f * nx - 0.866f * ny) * strength).coerceIn(-0.5f, 0.5f)
                        onChange(nr, ng, nb)
                    }
                },
        ) {
            Canvas(modifier = Modifier.matchParentSize()) {
                val radius = size.minDimension / 2f
                val center = Offset(size.width / 2f, size.height / 2f)
                // Farbkreis-Segmente zeichnen
                val steps = 36
                for (i in 0 until steps) {
                    val deg = i * (360f / steps)
                    val color = Color.hsv(deg, 0.85f, 0.9f)
                    drawArc(
                        color = color,
                        startAngle = deg,
                        sweepAngle = (360f / steps) + 1f,
                        useCenter = true,
                    )
                }
                // Neutrale Mitte
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0xFF1F2937), Color(0x001F2937)),
                        center = center,
                        radius = radius,
                    ),
                    radius = radius,
                    center = center,
                )
                drawCircle(color = Color(0xFF334155), radius = radius - 1f, center = center, style = Stroke(2f))
                // Griffpunkt
                val handle = Offset(center.x + px * (radius - 6f), center.y + py * (radius - 6f))
                drawCircle(color = Color.White, radius = 6f, center = handle)
                drawCircle(color = Color.Black, radius = 6f, center = handle, style = Stroke(2f))
            }
        }
        Text(text = label, color = Color(0xFFCBD5E1), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * Kompaktes Live-Scope-Diagramm: RGB-Histogramm (links) + Luma-Waveform (rechts).
 */
@Composable
fun VideoScopesCanvas(scopes: VideoScopeData, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(Color(0xFF070A10), RoundedCornerShape(8.dp))
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(8.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // RGB-Histogramm
        Canvas(modifier = Modifier.weight(1f).height(84.dp)) {
            val w = size.width
            val h = size.height
            drawLine(Color(0xFF1E293B), Offset(0f, h * 0.5f), Offset(w, h * 0.5f), 1f)
            fun drawChannel(arr: FloatArray, color: Color) {
                if (arr.size < 2) return
                val path = Path()
                path.moveTo(0f, h)
                arr.forEachIndexed { idx, v ->
                    val x = idx.toFloat() / (arr.size - 1) * w
                    val y = h - v.coerceIn(0f, 1f) * h
                    path.lineTo(x, y)
                }
                path.lineTo(w, h)
                path.close()
                drawPath(path, color = color.copy(alpha = 0.22f))
                drawPath(path, color = color.copy(alpha = 0.85f), style = Stroke(1.3f))
            }
            drawChannel(scopes.histR, Color(0xFFFF5252))
            drawChannel(scopes.histG, Color(0xFF69F0AE))
            drawChannel(scopes.histB, Color(0xFF40C4FF))
        }

        // Luma-Waveform (Min/Avg/Max pro Bildspalte)
        Canvas(modifier = Modifier.weight(1f).height(84.dp)) {
            val w = size.width
            val h = size.height
            drawLine(Color(0xFF1E293B), Offset(0f, h * 0.25f), Offset(w, h * 0.25f), 1f)
            drawLine(Color(0xFF1E293B), Offset(0f, h * 0.50f), Offset(w, h * 0.50f), 1f)
            drawLine(Color(0xFF1E293B), Offset(0f, h * 0.75f), Offset(w, h * 0.75f), 1f)
            val cols = scopes.waveformCols
            if (cols >= 2) {
                for (c in 0 until cols) {
                    val x = (c.toFloat() / (cols - 1)) * w
                    val yMin = h - scopes.waveformMin[c].coerceIn(0f, 1f) * h
                    val yMax = h - scopes.waveformMax[c].coerceIn(0f, 1f) * h
                    val yAvg = h - scopes.waveformAvg[c].coerceIn(0f, 1f) * h
                    drawLine(Color(0xFF00E5FF).copy(alpha = 0.28f), Offset(x, yMin), Offset(x, yMax), 2f)
                    drawCircle(Color(0xFF00E5FF), radius = 1.6f, center = Offset(x, yAvg))
                }
            }
        }
    }
}

/** Kompaktes Floating-Scope-Overlay oben links auf der Video-Vorschau. */
@Composable
fun VideoScopesOverlay(engine: ProjectEngine, modifier: Modifier = Modifier) {
    val scopes = engine.latestScopes ?: return
    Surface(
        color = Color(0xCC06090F),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
            .padding(6.dp)
            .widthIfCompact(),
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SCOPES", color = Color(0xFF00E5FF), fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    "✕",
                    color = Color(0xFF94A3B8),
                    fontSize = 10.sp,
                    modifier = Modifier.clickable { engine.showVideoScopes = false },
                )
            }
            VideoScopesCanvas(scopes = scopes, modifier = Modifier.fillMaxWidth().height(58.dp))
        }
    }
}

private fun Modifier.widthIfCompact(): Modifier = this.then(Modifier.fillMaxWidth(0.58f))

private fun formatSigned(v: Float): String = "%+.2f".format(v)
private fun formatPct(v: Float): String = "%+d%%".format((v * 100f).roundToInt())
