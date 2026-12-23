package org.mlm.mages.ui.components.sheets

import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mages.shared.generated.resources.*
import org.koin.compose.koinInject
import org.mlm.mages.emoji.RecentEmojiStore
import org.mlm.mages.ui.theme.Spacing
import org.jetbrains.compose.resources.stringResource

@Composable
fun EmojiPickerSheet(
    onDismiss: () -> Unit,
    onEmojiSelected: (String) -> Unit,
    onScheduleEmoji: ((String) -> Unit)? = null,
    onOpenPacks: (() -> Unit)? = null,
    onTextReaction: ((String) -> Unit)? = null,
) {
    val recentStore: RecentEmojiStore = koinInject()
    val recent by recentStore.recent.collectAsState()

    var query by remember { mutableStateOf("") }
    val matches = remember(query) { filterEmojiEntries(query) }

    val categories = remember(recent) {
        if (recent.isEmpty()) {
            emojiCategories
        } else {
            listOf(EmojiCategory(Res.string.recent, recent.map { EmojiEntry(it.emoji) })) + emojiCategories
        }
    }

    var selectedCategory by remember(categories) { mutableStateOf(categories.first()) }
    val gridState = rememberLazyGridState()
    val searchGridState = rememberLazyGridState()

    // Reset grid scroll when category changes
    LaunchedEffect(selectedCategory) { gridState.scrollToItem(0) }
    LaunchedEffect(query) { searchGridState.scrollToItem(0) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            if (onOpenPacks != null) {
                TextButton(
                    onClick = onOpenPacks,
                    modifier = Modifier
                        .align(Alignment.End)
                        .padding(horizontal = Spacing.md)
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_image),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(Spacing.xs))
                    Text(stringResource(Res.string.quick_reactions_from_packs))
                }
            }

            TextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.md),
                placeholder = { Text(stringResource(Res.string.search_emoji)) },
                singleLine = true,
            )

            val textReaction = query.trim()
            if (onTextReaction != null && textReaction.isNotEmpty()) {
                TextButton(
                    onClick = {
                        onTextReaction(textReaction)
                        onDismiss()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md),
                ) {
                    Text(
                        stringResource(Res.string.react_with_text, textReaction),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (query.isEmpty()) {
                SecondaryScrollableTabRow(
                    selectedTabIndex = categories.indexOf(selectedCategory),
                    edgePadding = Spacing.md,
                    divider = {},
                ) {
                    categories.forEach { category ->
                        Tab(
                            selected = category == selectedCategory,
                            onClick = { selectedCategory = category },
                            text = { Text(stringResource(category.name), style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }

                EmojiGrid(
                    emojis = selectedCategory.emojis,
                    state = gridState,
                    onEmojiSelected = onEmojiSelected,
                    onScheduleEmoji = onScheduleEmoji,
                    onDismiss = onDismiss,
                )
            } else if (matches.isEmpty()) {
                Text(
                    text = stringResource(Res.string.search_no_results),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.md),
                )
            } else {
                EmojiGrid(
                    emojis = matches,
                    state = searchGridState,
                    onEmojiSelected = onEmojiSelected,
                    onScheduleEmoji = onScheduleEmoji,
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun EmojiGrid(
    emojis: List<EmojiEntry>,
    state: LazyGridState,
    onEmojiSelected: (String) -> Unit,
    onScheduleEmoji: ((String) -> Unit)?,
    onDismiss: () -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 48.dp),
        state = state,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 360.dp),
        contentPadding = PaddingValues(
            start = Spacing.md,
            end = Spacing.md,
            top = Spacing.sm,
            bottom = Spacing.xl,
        ),
    ) {
        items(emojis) { entry ->
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .combinedClickable(
                        onClick = { onEmojiSelected(entry.emoji); onDismiss() },
                        onLongClick = { onScheduleEmoji?.invoke(entry.emoji); onDismiss() },
                        onLongClickLabel = stringResource(Res.string.send_later),
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(entry.emoji, fontSize = 24.sp, textAlign = TextAlign.Center)
            }
        }
    }
}
