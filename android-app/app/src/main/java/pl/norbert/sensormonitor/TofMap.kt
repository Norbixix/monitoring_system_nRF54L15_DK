package pl.norbert.sensormonitor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val palette = listOf(Color(0xFF414487), Color(0xFF2A788E), Color(0xFF22A884),
    Color(0xFF7AD151), Color(0xFFFDE725))

private fun distanceColor(mm: Int): Color {
    // Saturate the colour scale only, never the value shown in a cell.
    val position = (mm / 1000f).coerceIn(0f, 4f)
    val index = position.toInt().coerceAtMost(3)
    return lerp(palette[index], palette[index + 1], position - index)
}

@Composable
fun TofMap(frame: TofMessage.Frame?, modifier: Modifier = Modifier) {
    val labels = remember(frame) { List(64) { frame?.millimetres?.get(it)?.let(TofProtocol::centimetres) ?: "--" } }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth().aspectRatio(1f).testTag("tof-grid")) {
        val cellWidth = with(density) { (maxWidth / 8 - 2.dp).toPx() }
        // Keep all 64 labels readable, including -3276.8, at the user's font scale.
        val font = remember(labels, cellWidth, density.fontScale) {
            var size = 12f
            while (size > 5f && labels.any {
                measurer.measure(it, TextStyle(fontSize = size.sp, fontFamily = FontFamily.Monospace)).size.width > cellWidth
            }) size -= 0.5f
            size.sp
        }
        Column(Modifier.fillMaxSize()) {
            repeat(8) { row ->
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    repeat(8) { column ->
                        val index = row * 8 + column
                        val mm = frame?.millimetres?.get(index)
                        val background = mm?.let(::distanceColor) ?: Color(0xFFF0F3F2)
                        Box(Modifier.weight(1f).fillMaxHeight().background(background)
                            .border(0.5.dp, Color.White)
                            .testTag("tof-cell-$index")
                            .semantics { contentDescription = "Wiersz ${row + 1}, kolumna ${column + 1}: ${labels[index]} cm" },
                            contentAlignment = Alignment.Center) {
                            Text(labels[index], color = if (background.luminance() > 0.35f) Color(0xFF17211E) else Color.White,
                                fontSize = font, fontFamily = FontFamily.Monospace,
                                maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TofLegend() {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf(0, 100, 200, 300, 400).forEachIndexed { index, cm ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(palette[index]))
                Spacer(Modifier.width(4.dp))
                Text("$cm", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
