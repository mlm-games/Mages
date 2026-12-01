package org.mlm.mages.ui.components.message

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import mages.shared.generated.resources.*
import org.mlm.mages.matrix.PollData
import org.mlm.mages.matrix.PollKind
import org.mlm.mages.matrix.PollOption
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.pluralStringResource

@Composable
fun PollBubble(
    poll: PollData,
    isMine: Boolean,
    onVote: (String) -> Unit,
    onScheduleVote: ((String) -> Unit)? = null,
    onEndPoll: () -> Unit,
    onScheduleEnd: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val showResults = poll.isEnded || poll.kind == PollKind.Disclosed

    val contentColor = if (isMine) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant
    val accentColor = if (isMine) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.secondary
    val winnerColor = MaterialTheme.colorScheme.tertiary

    Column(modifier = modifier.widthIn(min = 220.dp, max = 300.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (poll.isEnded) {
                Icon(
                    painter = painterResource(Res.drawable.ic_emoji_events),
                    contentDescription = stringResource(Res.string.ended),
                    tint = winnerColor,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = poll.question,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = contentColor
            )
        }

        if (poll.isEnded) {
            Text(
                text = stringResource(Res.string.poll_ended),
                style = MaterialTheme.typography.labelSmall,
                color = winnerColor,
                modifier = Modifier.padding(top = 2.dp)
            )
        } else if (poll.kind == PollKind.Undisclosed) {
            Text(
                text = stringResource(Res.string.results_hidden_until_ended),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.6f),
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        if (poll.maxSelections > 1 && !poll.isEnded) {
            Text(
                text = stringResource(Res.string.select_up_to, poll.maxSelections),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.6f),
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        Spacer(Modifier.height(10.dp))

        poll.options.forEachIndexed { index, option ->
            PollOptionItem(
                option = option,
                totalVotes = poll.totalVotes,
                showResults = showResults,
                enabled = !poll.isEnded,
                isMine = isMine,
                onClick = { onVote(option.id) },
                onScheduleVote = onScheduleVote,
            )
            if (index < poll.options.lastIndex) {
                Spacer(Modifier.height(6.dp))
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = pluralStringResource(Res.plurals.poll_vote_count, poll.totalVotes.toInt(), poll.totalVotes),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.7f)
            )

            if (isMine && !poll.isEnded) {
                Text(
                    text = stringResource(Res.string.end_poll),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .combinedClickable(
                            onClick = onEndPoll,
                            onLongClick = { onScheduleEnd?.invoke() },
                            onLongClickLabel = stringResource(Res.string.send_later),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun PollOptionItem(
    option: PollOption,
    totalVotes: Long,
    showResults: Boolean,
    enabled: Boolean,
    isMine: Boolean,
    onClick: () -> Unit,
    onScheduleVote: ((String) -> Unit)? = null,
) {
    val contentColor = if (isMine) MaterialTheme.colorScheme.onPrimaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant
    val accentColor = if (isMine) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.secondary
    val winnerColor = MaterialTheme.colorScheme.tertiary

    val percentage = if (totalVotes > 0) option.votes.toFloat() / totalVotes.toFloat() else 0f
    val animatedProgress by animateFloatAsState(
        targetValue = if (showResults) percentage else 0f,
        animationSpec = tween(300),
        label = "progress"
    )

    val borderColor = when {
        option.isWinner -> winnerColor.copy(alpha = 0.7f)
        option.isSelected -> accentColor.copy(alpha = 0.7f)
        else -> contentColor.copy(alpha = 0.3f)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(contentColor.copy(alpha = 0.06f))
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .combinedClickable(
                enabled = enabled,
                onClick = onClick,
                onLongClick = { onScheduleVote?.invoke(option.id) },
                onLongClickLabel = stringResource(Res.string.send_later),
            )
    ) {
        if (showResults && percentage > 0) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(animatedProgress)
                    .background(
                        when {
                            option.isWinner -> winnerColor.copy(alpha = 0.25f)
                            else -> accentColor.copy(alpha = 0.2f)
                        }
                    )
            )
        }

        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = if (option.isSelected) painterResource(Res.drawable.ic_check_circle) else painterResource(Res.drawable.ic_circle),
                contentDescription = null,
                tint = when {
                    option.isWinner -> winnerColor
                    option.isSelected -> accentColor
                    else -> contentColor.copy(alpha = 0.5f)
                },
                modifier = Modifier.size(18.dp)
            )

            Spacer(Modifier.width(8.dp))

            Text(
                text = option.text,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (option.isSelected || option.isWinner) FontWeight.Medium else FontWeight.Normal,
                color = contentColor,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )

            if (showResults) {
                Text(
                    text = "${(percentage * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = when {
                        option.isWinner -> winnerColor
                        else -> accentColor
                    }
                )
            }
        }
    }
}