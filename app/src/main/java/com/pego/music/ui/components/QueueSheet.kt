package com.pego.music.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.pego.music.domain.model.TrackItem
import com.pego.music.ui.theme.PegoCard
import com.pego.music.ui.theme.PegoGreen
import com.pego.music.ui.theme.PegoSurface
import com.pego.music.ui.theme.PegoTextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(
    currentTrack: TrackItem?,
    queue: List<TrackItem>,
    onDismiss: () -> Unit,
    onSelectTrack: (TrackItem) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val currentIdx = queue.indexOfFirst { it.id == currentTrack?.id }
    val upcomingTracks = if (currentIdx >= 0 && currentIdx + 1 < queue.size) {
        queue.subList(currentIdx + 1, queue.size)
    } else {
        emptyList()
    }
    val earlierTracks = if (currentIdx > 0) {
        queue.subList(0, currentIdx)
    } else {
        emptyList()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = PegoSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = "Fila de reproducción",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
            )
            Spacer(modifier = Modifier.height(14.dp))

            currentTrack?.let { playing ->
                Text(
                    text = "Sonando ahora",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = PegoTextSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                QueueTrackRow(
                    track = playing,
                    isCurrent = true,
                    onClick = onDismiss
                )
                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = PegoCard)
                Spacer(modifier = Modifier.height(12.dp))
            }

            Text(
                text = "A continuación (${upcomingTracks.size})",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = PegoTextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))

            if (upcomingTracks.isEmpty() && earlierTracks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No hay más canciones en la cola",
                        style = MaterialTheme.typography.bodyMedium,
                        color = PegoTextSecondary
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    contentPadding = PaddingValues(bottom = 12.dp)
                ) {
                    itemsIndexed(
                        items = upcomingTracks,
                        key = { idx, t -> "up_${idx}_${t.id}" }
                    ) { _, track ->
                        QueueTrackRow(
                            track = track,
                            isCurrent = false,
                            onClick = {
                                onSelectTrack(track)
                                onDismiss()
                            }
                        )
                    }

                    if (earlierTracks.isNotEmpty()) {
                        item(key = "earlier_header") {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Anteriores en esta lista (${earlierTracks.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = PegoTextSecondary,
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        }
                        itemsIndexed(
                            items = earlierTracks,
                            key = { idx, t -> "prev_${idx}_${t.id}" }
                        ) { _, track ->
                            QueueTrackRow(
                                track = track,
                                isCurrent = false,
                                onClick = {
                                    onSelectTrack(track)
                                    onDismiss()
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueTrackRow(
    track: TrackItem,
    isCurrent: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isCurrent) PegoCard else PegoSurface)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (track.bestCoverUrl.isNotBlank()) {
            AsyncImage(
                model = track.bestCoverUrl,
                contentDescription = track.cleanTitle,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(6.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(PegoCard),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.MusicNote,
                    contentDescription = null,
                    tint = PegoTextSecondary
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.cleanTitle.ifBlank { track.title },
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (isCurrent) PegoGreen else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = track.artist,
                style = MaterialTheme.typography.bodySmall,
                color = PegoTextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (isCurrent) {
            Icon(
                imageVector = Icons.Rounded.GraphicEq,
                contentDescription = "Sonando",
                tint = PegoGreen,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
