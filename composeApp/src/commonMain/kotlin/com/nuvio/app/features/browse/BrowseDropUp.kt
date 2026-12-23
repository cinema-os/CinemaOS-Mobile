package com.nuvio.app.features.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.PlatformBackHandler
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.browse_calendar_title
import nuvio.composeapp.generated.resources.browse_live_tv_title
import nuvio.composeapp.generated.resources.compose_settings_root_downloads_title
import nuvio.composeapp.generated.resources.music_title
import org.jetbrains.compose.resources.stringResource

/**
 * Drop-up menu opened from the dock's Browse button. Fills its parent with a transparent
 * dismiss layer and anchors a small rounded menu to the bottom centre, [bottomInset] above
 * the parent's bottom edge (just above the dock). Every row closes the menu first.
 */
@Composable
fun BrowseDropUp(
    onDismiss: () -> Unit,
    bottomInset: Dp,
    onMusicClick: () -> Unit,
    onLiveTvClick: () -> Unit,
    onCalendarClick: () -> Unit,
    onDownloadsClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PlatformBackHandler(enabled = true, onBack = onDismiss)
    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .padding(bottom = bottomInset + 8.dp)
                .width(240.dp)
                // Swallow taps on the menu body so they don't reach the dismiss layer.
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = {}),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 6.dp,
            shadowElevation = 12.dp,
        ) {
            Column(modifier = Modifier.padding(vertical = 8.dp)) {
                DropUpRow(Icons.Rounded.MusicNote, stringResource(Res.string.music_title)) { onDismiss(); onMusicClick() }
                DropUpRow(Icons.Rounded.LiveTv, stringResource(Res.string.browse_live_tv_title)) { onDismiss(); onLiveTvClick() }
                DropUpRow(Icons.Rounded.CalendarMonth, stringResource(Res.string.browse_calendar_title)) { onDismiss(); onCalendarClick() }
                DropUpRow(Icons.Rounded.Download, stringResource(Res.string.compose_settings_root_downloads_title)) { onDismiss(); onDownloadsClick() }
            }
        }
    }
}

@Composable
private fun DropUpRow(icon: ImageVector, title: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .width(224.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
    }
}
