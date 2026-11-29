package app.stilodiag.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.stilodiag.Controller
import app.stilodiag.Mark
import app.stilodiag.MarkKind
import app.stilodiag.Point
import app.stilodiag.obd.Sensor
import app.stilodiag.obd.Sensors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** Nice rounded axis [low, high] with a minimum span, so noise does not fill the whole chart. */
internal fun axisRange(lo: Double, hi: Double): Pair<Double, Double> {
    val span = max(hi - lo, max(abs(hi) * 0.1, 1.0))
    val step = 10.0.pow(floor(log10(span))).let { s -> if (span / s > 5) s * 2 else if (span / s > 2) s else s / 2 }
    val mid = (lo + hi) / 2
    val low = floor(minOf(lo, mid - span / 2) / step) * step
    val high = ceil(maxOf(hi, mid + span / 2) / step) * step
    return (if (lo >= 0) max(0.0, low) else low) to high
}

/** One chart per sensor, all sharing the same time axis. Touch to read the value at that moment on all of them. */
@Composable
fun SensorChart(
    sensor: Sensor,
    points: List<Point>,
    marks: List<Mark>,
    now: Long,
    cursor: Long?,
    paused: Boolean,
    onCursor: (Long?) -> Unit,
) {
    val c = LocalChartColors.current
    val measurer = rememberTextMeasurer()
    val start = now - Controller.WINDOW_MS
    val visible = points.filter { it.t >= start }
    val atCursor = cursor?.let { cur -> visible.minByOrNull { abs(it.t - cur) } }
    val shown = atCursor ?: visible.lastOrNull()
    val currentNow by rememberUpdatedState(now)

    Column(
        Modifier
            .fillMaxWidth()
            .background(c.surface, RoundedCornerShape(12.dp))
            .padding(12.dp)
            .semantics(mergeDescendants = true) {} // read out as one: name, value, unit
    ) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(sensor.name, color = c.muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (atCursor != null)
                Text("pre ${(now - atCursor.t) / 1000} s", color = c.muted, style = MaterialTheme.typography.bodySmall)
            Text(shown?.let { Sensors.format(it.v) } ?: "–", color = c.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Text(sensor.unit, color = c.muted, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(4.dp))
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(84.dp)
                .pointerInput(Unit) {
                    fun at(x: Float) = currentNow - Controller.WINDOW_MS + (x.coerceIn(0f, size.width.toFloat()) / size.width * Controller.WINDOW_MS).toLong()
                    detectHorizontalDragGestures { change, _ -> onCursor(at(change.position.x)) }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { onCursor(currentNow - Controller.WINDOW_MS + (it.x / size.width * Controller.WINDOW_MS).toLong()) },
                        onDoubleTap = { onCursor(null) },
                    )
                }
        ) {
            val w = size.width
            val h = size.height
            for (y in listOf(0f, h / 2, h)) drawLine(c.grid, Offset(0f, y), Offset(w, y), 1.dp.toPx())
            if (visible.isEmpty()) return@Canvas

            val (lo, hi) = axisRange(visible.minOf { it.v }, visible.maxOf { it.v })
            fun x(t: Long) = (t - start).toFloat() / Controller.WINDOW_MS * w
            fun y(v: Double) = (h - (v - lo) / (hi - lo) * h).toFloat()

            // A long pause is drawn as a gap, not bridged with an invented line.
            val gap = if (sensor.fast) 4_000L else 20_000L
            val path = Path()
            var prev: Point? = null
            for (p in visible) {
                val last = prev
                if (last == null || p.t - last.t > gap) path.moveTo(x(p.t), y(p.v)) else path.lineTo(x(p.t), y(p.v))
                prev = p
            }
            clipRect {
                for (m in marks) drawLine(
                    color = when (m.kind) {
                        MarkKind.Fault -> c.fault
                        MarkKind.User -> c.user
                        MarkKind.Info -> c.muted
                    },
                    start = Offset(x(m.t), 0f),
                    end = Offset(x(m.t), h),
                    strokeWidth = 2.dp.toPx(),
                    pathEffect = dash(m.kind)?.let { d -> PathEffect.dashPathEffect(FloatArray(2) { d.toPx() }) },
                )
                drawPath(path, c.line, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            if (atCursor != null) {
                drawLine(c.muted, Offset(x(atCursor.t), 0f), Offset(x(atCursor.t), h), 1.dp.toPx())
                drawCircle(c.surface, 6.dp.toPx(), Offset(x(atCursor.t), y(atCursor.v)))
                drawCircle(c.line, 4.dp.toPx(), Offset(x(atCursor.t), y(atCursor.v)))
            } else shown?.let {
                drawCircle(c.surface, 6.dp.toPx(), Offset(x(it.t), y(it.v)))
                drawCircle(c.line, 4.dp.toPx(), Offset(x(it.t), y(it.v)))
            }
            val style = MaterialThemeLabel.copy(color = c.muted)
            drawText(measurer, Sensors.format(hi), Offset(2.dp.toPx(), 1.dp.toPx()), style)
            val low = measurer.measure(Sensors.format(lo), style)
            drawText(low, topLeft = Offset(2.dp.toPx(), h - low.size.height))
        }
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            for (t in listOf("−60 s", "−30 s", if (paused) "pauza" else "sada")) Text(t, color = c.muted, fontSize = 10.sp, lineHeight = 12.sp)
        }
    }
}

/** Faults are solid; the other kinds differ in dash as well as color. */
private fun dash(kind: MarkKind) = when (kind) {
    MarkKind.Fault -> null
    MarkKind.User -> 6.dp
    MarkKind.Info -> 2.dp
}

/** Says what the vertical lines currently on the charts mean. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkLegend(kinds: Set<MarkKind>) {
    val c = LocalChartColors.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        for (kind in MarkKind.entries.filter { it in kinds }) Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val color = when (kind) {
                MarkKind.Fault -> c.fault
                MarkKind.User -> c.user
                MarkKind.Info -> c.muted
            }
            Canvas(Modifier.size(width = 6.dp, height = 16.dp)) {
                drawLine(
                    color, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 2.dp.toPx(),
                    pathEffect = dash(kind)?.let { d -> PathEffect.dashPathEffect(FloatArray(2) { d.toPx() / 2 }) },
                )
            }
            Text(
                when (kind) {
                    MarkKind.Fault -> "nova greška"
                    MarkKind.User -> "tvoja oznaka"
                    MarkKind.Info -> "prekid veze / ECU"
                },
                style = MaterialTheme.typography.bodySmall, color = c.muted,
            )
        }
    }
}

private val MaterialThemeLabel = androidx.compose.ui.text.TextStyle(fontSize = 10.sp)
