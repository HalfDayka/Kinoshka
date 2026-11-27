package hd.kinoshka.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.local.AnimeRatingPoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Компактный график истории community-рейтинга аниме.
 *
 * Без внешних chart-зависимостей: Canvas + MaterialTheme-цвета, одинаково работает
 * на телефоне, desktop и ТВ. Вызывать при >= 2 точках: для одной точки достаточно
 * текста «Рейтинг: X» (см. карточку на странице деталей).
 */
@Composable
fun AnimeRatingHistoryChart(
    points: List<AnimeRatingPoint>,
    currentScore: Double?,
    modifier: Modifier = Modifier
) {
    val sorted = remember(points) {
        points.filter { it.atMillis > 0 && it.score.isFinite() && it.score > 0.0 }
            .sortedBy { it.atMillis }
    }
    if (sorted.isEmpty()) return

    val minScore = sorted.minOf { it.score }
    val maxScore = sorted.maxOf { it.score }
    val cleanCurrent = currentScore?.takeIf { it.isFinite() && it > 0.0 }
    val values = sorted.map { it.score } + listOfNotNull(cleanCurrent)
    val lo = values.minOrNull() ?: 0.0
    val hi = values.maxOrNull() ?: 0.0
    // Плоский ряд (все оценки равны) не должен схлопываться в линию на краю.
    val padding = ((hi - lo) * 0.15).coerceAtLeast(0.15)
    val minY = (lo - padding).coerceAtLeast(0.0)
    val maxY = (hi + padding).coerceAtMost(10.0)
    val span = (maxY - minY).coerceAtLeast(0.001)

    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = lineColor.copy(alpha = 0.16f)
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
    val currentColor = MaterialTheme.colorScheme.tertiary
    val firstDate = remember(sorted) { formatHistoryDate(sorted.first().atMillis) }
    val lastDate = remember(sorted) { formatHistoryDate(sorted.last().atMillis) }

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            ChartCaption("мин %.1f".format(Locale.US, minScore))
            ChartCaption("макс %.1f".format(Locale.US, maxScore))
            ChartCaption("сейчас %.1f".format(Locale.US, cleanCurrent ?: sorted.last().score))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
        ) {
            val left = 4.dp.toPx()
            val right = size.width - 4.dp.toPx()
            val top = 6.dp.toPx()
            val bottom = size.height - 6.dp.toPx()
            if (right <= left || bottom <= top) return@Canvas

            fun yFor(score: Double): Float =
                (bottom - ((score - minY) / span * (bottom - top))).toFloat()

            // Три опорные линии: минимум, середина, максимум.
            listOf(minY, (minY + maxY) / 2.0, maxY).distinct().forEach { value ->
                val y = yFor(value)
                drawLine(
                    color = gridColor,
                    start = Offset(left, y),
                    end = Offset(right, y),
                    strokeWidth = 1f
                )
            }

            val count = sorted.size
            fun xFor(index: Int): Float =
                if (count <= 1) (left + right) / 2f
                else left + (right - left) * index / (count - 1).toFloat()

            val linePath = Path()
            val fillPath = Path()
            sorted.forEachIndexed { index, point ->
                val x = xFor(index)
                val y = yFor(point.score)
                if (index == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, bottom)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(xFor(count - 1), bottom)
            fillPath.close()

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(fillColor, Color.Transparent),
                    startY = top,
                    endY = bottom
                )
            )
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
            )

            // Точки — только пока их немного, иначе линия превращается в шум.
            if (count <= 40) {
                sorted.forEachIndexed { index, point ->
                    drawCircle(
                        color = lineColor,
                        radius = 2.5.dp.toPx(),
                        center = Offset(xFor(index), yFor(point.score))
                    )
                }
            }

            if (cleanCurrent != null && cleanCurrent in minY..maxY) {
                val y = yFor(cleanCurrent)
                drawLine(
                    color = currentColor,
                    start = Offset(left, y),
                    end = Offset(right, y),
                    strokeWidth = 1.5.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            ChartCaption(firstDate)
            ChartCaption("${sorted.size} точек")
            ChartCaption(lastDate)
        }
    }
}

@Composable
private fun ChartCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/**
 * Ближайшая к [atMillis] оценка в пределах [toleranceMs]. Полезно пикеру серий:
 * у серии может не быть собственной точки — берём последнюю известную оценку
 * вокруг даты выхода. null — истории рядом нет.
 */
fun ratingAtOrNear(
    points: List<AnimeRatingPoint>,
    atMillis: Long,
    toleranceMs: Long
): Double? {
    if (points.isEmpty() || toleranceMs < 0) return null
    val nearest = points.minByOrNull { abs(it.atMillis - atMillis) } ?: return null
    return nearest.score.takeIf { abs(nearest.atMillis - atMillis) <= toleranceMs }
}

private fun formatHistoryDate(atMillis: Long): String = runCatching {
    Instant.ofEpochMilli(atMillis)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd.MM.yy", Locale.forLanguageTag("ru")))
}.getOrDefault("")
