package hd.kinoshka.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.data.source.AniStreamEpisode
import hd.kinoshka.app.data.source.AniStreamReaction
import hd.kinoshka.app.data.source.AniStreamTitle
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import hd.kinoshka.app.ui.components.rememberKinoSheetState
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * "Кто смотрел" block for a title page.
 *
 * The partner API is metadata-only: this block shows streamers and their episodes,
 * and every episode opens the AniStream page in an external browser/app. No video
 * is resolved or proxied here.
 */
@Composable
fun AniStreamWatchersBlock(
    title: AniStreamTitle,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (title.reactions.isEmpty()) return
    var selected by remember(title.externalKey) { mutableStateOf<AniStreamReaction?>(null) }

    ElevatedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Кто смотрел",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                title.pageUrl?.takeIf { it.isNotBlank() }?.let { url ->
                    Text(
                        text = "Все реакции",
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onOpenUrl(url) }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            if (title.reactions.size >= 3) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(
                        if (title.reactions.size >= 5) (-12).dp else 8.dp
                    )
                ) {
                    title.reactions.forEach { reaction ->
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape)
                                .clickable { selected = reaction }
                        ) {
                            StreamerAvatar(
                                url = reaction.reactioner.avatarUrl,
                                name = reaction.reactioner.name,
                                size = 56
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    title.reactions.forEach { reaction ->
                        WatcherChip(
                            reaction = reaction,
                            onClick = { selected = reaction }
                        )
                    }
                }
            }
        }
    }

    selected?.let { reaction ->
        ReactionSheet(
            reaction = reaction,
            onOpenUrl = onOpenUrl,
            onDismiss = { selected = null }
        )
    }
}

@Composable
private fun WatcherChip(
    reaction: AniStreamReaction,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StreamerAvatar(
                url = reaction.reactioner.avatarUrl,
                name = reaction.reactioner.name,
                size = 48
            )
            Column(modifier = Modifier.widthIn(max = 132.dp)) {
                Text(
                    text = reaction.reactioner.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReactionSheet(
    reaction: AniStreamReaction,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberKinoSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                StreamerAvatar(
                    url = reaction.reactioner.avatarUrl,
                    name = reaction.reactioner.name,
                    size = 52
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = reaction.reactioner.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            HorizontalDivider()

            if (reaction.episodes.isEmpty()) {
                val profileUrl = reaction.reactioner.profileUrl
                Text(
                    text = if (profileUrl.isNullOrBlank()) {
                        "У этого стримера пока нет серий"
                    } else {
                        "Открыть профиль на AniStream"
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !profileUrl.isNullOrBlank()) {
                            profileUrl?.let(onOpenUrl)
                        }
                        .padding(vertical = 12.dp),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(reaction.episodes, key = { "${reaction.reactioner.id}:${it.number}:${it.title}" }) { episode ->
                        EpisodeRow(
                            episode = episode,
                            onOpenUrl = { url ->
                                onOpenUrl(url)
                                onDismiss()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: AniStreamEpisode,
    onOpenUrl: (String) -> Unit
) {
    val url = episode.url
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = !url.isNullOrBlank()) { url?.let(onOpenUrl) },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = episode.number.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = episode.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val meta = listOfNotNull(
                    formatDate(episode.releaseDate),
                    formatDuration(episode.durationSeconds)
                ).joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (!url.isNullOrBlank()) {
                Icon(
                    imageVector = Icons.Filled.OpenInNew,
                    contentDescription = "Открыть на AniStream",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun StreamerAvatar(url: String?, name: String, size: Int) {
    val shape = Modifier
        .size(size.dp)
        .clip(CircleShape)
    Box(
        modifier = shape.background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = name.firstOrNull()?.uppercase() ?: "?",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        if (!url.isNullOrBlank()) {
            val useProxy = shouldProxyAvatar(url)
            KinoshkaAsyncImage(
                model = if (useProxy) avatarProxyUrl(url) else url,
                contentDescription = name,
                modifier = Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                transparentWhileLoading = true,
                fallbackModel = if (useProxy) null else avatarProxyUrl(url)
            )
        }
    }
}

private fun avatarProxyUrl(original: String): String =
    "https://kinoshka.tw1.su/kinoshka/api/v1/anistream/avatar?url=" +
        URLEncoder.encode(original, "UTF-8")

/** These CDNs are commonly blocked on user networks; fetch them server-side. */
private fun shouldProxyAvatar(url: String): Boolean = listOf(
    "googleusercontent.com",
    "ggpht.com",
    "ytimg.com",
    "youtube.com",
    "userapi.com",
    "vk.com"
).any { url.contains(it, ignoreCase = true) }

private fun formatDuration(seconds: Int?): String? {
    val total = seconds?.takeIf { it > 0 } ?: return null
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    return if (hours > 0) {
        String.format(Locale.US, "%d ч %02d мин", hours, minutes)
    } else {
        String.format(Locale.US, "%d мин", minutes)
    }
}

private fun formatDate(value: String?): String? {
    val raw = value?.trim()?.takeIf { it.isNotBlank() } ?: return null
    return runCatching {
        val input = when {
            raw.length >= 10 -> raw.substring(0, 10)
            else -> raw
        }
        val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(input) ?: return null
        SimpleDateFormat("dd.MM.yyyy", Locale.US).format(parsed)
    }.getOrNull() ?: raw
}
