package org.mlm.mages.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.mlm.mages.ui.ScheduledMessage
import org.mlm.mages.ui.components.composer.ScheduleMessageSheet
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.viewmodel.RoomsViewModel

private fun formatScheduledTime(ms: Long): String =
    kotlinx.datetime.Instant.fromEpochMilliseconds(ms)
        .toLocalDateTime(TimeZone.currentSystemDefault())
        .toString()
        .replace('T', ' ')
        .take(16)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SendLaterScreen(
    viewModel: RoomsViewModel,
    onBack: () -> Unit,
) {
    val state by viewModel.state.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.send_later), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painterResource(Res.drawable.ic_arrow_back),
                            stringResource(Res.string.back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = Spacing.md),
        ) {
            items(state.scheduledMessages, key = { it.delayId }) { scheduled ->
                ScheduledRow(
                    scheduled = scheduled,
                    roomName = state.allItems.firstOrNull { it.roomId == scheduled.roomId }?.name
                        ?: scheduled.roomId,
                    onReschedule = { delayMs, cancelOnReply -> viewModel.rescheduleScheduled(scheduled, delayMs, cancelOnReply) },
                    onCancel = { viewModel.cancelScheduled(scheduled.delayId) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
private fun ScheduledRow(
    scheduled: ScheduledMessage,
    roomName: String,
    onReschedule: (Long, Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(scheduled.body, maxLines = 2) },
        supportingContent = {
            Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Spacing.xs)) {
                Text(roomName)
                Text(formatScheduledTime(scheduled.sendAtMs))
                if (scheduled.cancelOnReply) {
                    Text(stringResource(Res.string.send_later_cancel_on_reply))
                }
            }
        },
        trailingContent = {
            IconButton(onClick = onCancel) {
                Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.cancel))
            }
            IconButton(onClick = { expanded = true }) {
                Icon(painterResource(Res.drawable.ic_schedule), stringResource(Res.string.reschedule))
            }
            if (expanded) {
                ScheduleMessageSheet(
                    onSchedule = { delayMs, cancelOnReply ->
                        expanded = false
                        onReschedule(delayMs, cancelOnReply)
                    },
                    onDismiss = { expanded = false },
                )
            }
        },
    )
}
