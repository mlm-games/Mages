package org.mlm.mages.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.mlm.mages.ui.ScheduledMessage
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.viewmodel.RoomsViewModel

private fun formatScheduledTime(ms: Long): String =
    kotlinx.datetime.Instant.fromEpochMilliseconds(ms)
        .toLocalDateTime(TimeZone.currentSystemDefault())
        .toString()
        .replace('T', ' ')
        .take(16)

private fun delayUntil(hour: Int, daysFromToday: Int): Long {
    val zone = TimeZone.currentSystemDefault()
    val target = Clock.System.now().toLocalDateTime(zone).date
        .plus(daysFromToday, DateTimeUnit.DAY)
        .atTime(hour, 0)
        .toInstant(zone)
        .toEpochMilliseconds()
    return (target - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(60_000L)
}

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
                    onReschedule = { viewModel.rescheduleScheduled(scheduled, it) },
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
    onReschedule: (Long) -> Unit,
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
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.send_later_in_an_hour)) },
                    onClick = { expanded = false; onReschedule(3_600_000L) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.send_later_tomorrow_morning)) },
                    onClick = { expanded = false; onReschedule(delayUntil(9, 1)) },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.send_later_next_week)) },
                    onClick = { expanded = false; onReschedule(delayUntil(9, 7)) },
                )
            }
        },
    )
}
