package org.mlm.mages.ui.components.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlin.time.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import mages.shared.generated.resources.*
import mages.shared.generated.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.mlm.mages.ui.theme.Spacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleMessageSheet(
    onSchedule: (delayMs: Long, cancelOnReply: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var cancelOnReply by remember { mutableStateOf(true) }
    var pickDate by remember { mutableStateOf(false) }
    var pickTime by remember { mutableStateOf(false) }
    var chosenDateMs by remember { mutableStateOf(0L) }

    val zone = TimeZone.currentSystemDefault()
    val now = Clock.System.now()
    val localNow = now.toLocalDateTime(zone)
    val today = localNow.date

    fun delayTo(date: LocalDate, hour: Int, minute: Int = 0): Long =
        (date.atTime(hour, minute).toInstant(zone).toEpochMilliseconds() - Clock.System.now().toEpochMilliseconds())
            .coerceAtLeast(60_000L)

    fun timeOf(delayMs: Long): String =
        (Clock.System.now().toEpochMilliseconds() + delayMs)
            .let { Instant.fromEpochMilliseconds(it).toLocalDateTime(zone).time.toString().take(5) }

    val inOneHour = 3_600_000L
    val inTwoHours = 7_200_000L
    val thisEvening = delayTo(today, 18)
    val tomorrow = delayTo(today.plus(1, DateTimeUnit.DAY), 9)
    val saturday = today.plus((6 - today.dayOfWeek.ordinal + 7) % 7, DateTimeUnit.DAY)
    val nextWeekend = delayTo(saturday, 9)
    val monday = today.plus((7 - today.dayOfWeek.ordinal) % 7, DateTimeUnit.DAY)
    val nextWeek = delayTo(monday, 9)

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg)) {
            Text(stringResource(Res.string.schedule_message), style = MaterialTheme.typography.titleMedium)
            LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                item {
                    ScheduleOption(Res.drawable.ic_schedule, stringResource(Res.string.send_later_in_an_hour), timeOf(inOneHour)) {
                        onSchedule(inOneHour, cancelOnReply)
                    }
                    ScheduleOption(Res.drawable.ic_history, stringResource(Res.string.send_later_in_two_hours), timeOf(inTwoHours)) {
                        onSchedule(inTwoHours, cancelOnReply)
                    }
                    ScheduleOption(Res.drawable.ic_bedtime, stringResource(Res.string.send_later_this_evening), timeOf(thisEvening)) {
                        onSchedule(thisEvening, cancelOnReply)
                    }
                    ScheduleOption(Res.drawable.ic_sunny, stringResource(Res.string.send_later_tomorrow), timeOf(tomorrow)) {
                        onSchedule(tomorrow, cancelOnReply)
                    }
                    ScheduleOption(Res.drawable.ic_calendar_month, stringResource(Res.string.send_later_next_weekend), timeOf(nextWeekend)) {
                        onSchedule(nextWeekend, cancelOnReply)
                    }
                    ScheduleOption(Res.drawable.ic_date_range, stringResource(Res.string.send_later_next_week), timeOf(nextWeek)) {
                        onSchedule(nextWeek, cancelOnReply)
                    }
                    ScheduleOption(Res.drawable.ic_event, stringResource(Res.string.send_later_pick_date_and_time), null) {
                        pickDate = true
                    }
                }
            }
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(Res.drawable.ic_mail), contentDescription = null)
                Text(
                    stringResource(Res.string.send_later_cancel_on_new_message),
                    modifier = Modifier.weight(1f).padding(horizontal = Spacing.sm),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(checked = cancelOnReply, onCheckedChange = { cancelOnReply = it })
            }
        }
    }

    if (pickDate) {
        val dateState = rememberDatePickerState()
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    pickDate = false
                    dateState.selectedDateMillis?.let { chosenDateMs = it; pickTime = true }
                }) { Text(stringResource(Res.string.send_later_pick_date_and_time)) }
            },
            dismissButton = {
                TextButton(onClick = { pickDate = false }) { Text(stringResource(Res.string.cancel)) }
            },
        ) { DatePicker(state = dateState) }
    }

    if (pickTime) {
        val timeState = rememberTimePickerState()
        TimePickerDialog(
            onDismissRequest = { pickTime = false },
            title = { Text(stringResource(Res.string.send_later_pick_date_and_time)) },
            confirmButton = {
                TextButton(onClick = {
                    pickTime = false
                    val target = Instant.fromEpochMilliseconds(chosenDateMs)
                        .toLocalDateTime(zone)
                        .date
                        .atTime(timeState.hour, timeState.minute)
                        .toInstant(zone)
                        .toEpochMilliseconds()
                    onSchedule((target - Clock.System.now().toEpochMilliseconds()).coerceAtLeast(60_000L), cancelOnReply)
                }) { Text(stringResource(Res.string.send)) }
            },
            dismissButton = {
                TextButton(onClick = { pickTime = false }) { Text(stringResource(Res.string.cancel)) }
            },
        ) { TimePicker(state = timeState) }
    }
}

@Composable
private fun ScheduleOption(icon: DrawableResource, label: String, time: String?, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = time?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        leadingContent = { Icon(painterResource(icon), contentDescription = null) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}
