package hd.kinoshka.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Левая иконка плитки серии, как в beta.2:
 *  - просмотрено — светлый круг с галочкой;
 *  - не просмотрено — тёмный круг с треугольником Play.
 *
 * Круг крупный (40dp), поэтому состояние читается с первого взгляда, а не
 * только по приглушённому цвету строки.
 */
@Composable
fun EpisodeStatusBadge(
    watched: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp
) {
    val container = if (watched) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val content = if (watched) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = CircleShape,
        color = container,
        contentColor = content,
        modifier = modifier
            .size(size)
            .semantics {
                contentDescription = if (watched) "Просмотрено" else "Не просмотрено"
            }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (watched) Icons.Rounded.Check else Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(size * 0.52f)
            )
        }
    }
}
