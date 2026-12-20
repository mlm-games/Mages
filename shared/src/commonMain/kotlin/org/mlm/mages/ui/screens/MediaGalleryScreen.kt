package org.mlm.mages.ui.screens

import org.jetbrains.compose.resources.painterResource
import androidx.compose.animation.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.koin.compose.koinInject
import org.mlm.mages.AttachmentKind
import org.mlm.mages.MatrixService
import org.mlm.mages.MessageEvent
import org.mlm.mages.platform.ShareContent
import org.mlm.mages.platform.ShareOutcome
import org.mlm.mages.platform.rememberFileOpener
import org.mlm.mages.platform.rememberShareHandler
import org.mlm.mages.ui.components.blurHashBackground
import org.mlm.mages.ui.components.core.LoadMoreButton
import org.mlm.mages.ui.components.rememberBlurHashImage
import org.mlm.mages.ui.components.viewer.ImageViewerOverlay
import org.mlm.mages.ui.components.viewer.imageViewerItems
import org.mlm.mages.ui.components.viewer.loadImageForViewing
import org.mlm.mages.ui.theme.Spacing
import org.mlm.mages.ui.util.formatBytes
import org.mlm.mages.ui.util.formatDuration
import org.mlm.mages.ui.util.monthYearLabel
import org.mlm.mages.ui.util.secondaryClick
import org.mlm.mages.ui.viewmodel.ExtractedLink
import org.mlm.mages.ui.viewmodel.MediaGalleryViewModel
import org.mlm.mages.ui.viewmodel.MediaTab
import mages.shared.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.mlm.mages.ui.animation.LocalReduceMotion
import org.mlm.mages.ui.components.snackbar.SnackbarManager
import org.mlm.mages.ui.components.snackbar.snackbarHost
import org.mlm.mages.ui.components.snackbar.rememberErrorPoster

@Composable
fun MediaGalleryScreen(
    viewModel: MediaGalleryViewModel,
    onBack: () -> Unit,
    onOpenAttachment: (MessageEvent) -> Unit,
    onForward: (List<String>) -> Unit
) {
    val state by viewModel.state.collectAsState()
    val uriHandler = LocalUriHandler.current
    val shareHandler = rememberShareHandler()
    val openExternal = rememberFileOpener()
    var selectedTab by remember { mutableStateOf(MediaTab.Images) }
    val reduceMotion = LocalReduceMotion.current
    val snackbarManager: SnackbarManager = koinInject()
    val postError = rememberErrorPoster(snackbarManager)
    val service: MatrixService = koinInject()
    val scope = rememberCoroutineScope()
    val copiedLabel = stringResource(Res.string.copied_to_clipboard)
    val shareFailedLabel = stringResource(Res.string.share_failed)
    val downloadFailedLabel = stringResource(Res.string.download_failed)

    var openedImageKey by remember { mutableStateOf<String?>(null) }
    val viewerItems = remember(state.allEvents, state.thumbnails) {
        imageViewerItems(state.allEvents) { event -> state.thumbnails[event.eventId] }
    }
    val viewerStartIndex = viewerItems.indexOfFirst { it.event.itemId == openedImageKey }

    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is MediaGalleryViewModel.Event.ShowError -> {
                    postError(event.message)
                }
                is MediaGalleryViewModel.Event.ShowSuccess -> {
                    snackbarManager.show(event.message)
                }
                is MediaGalleryViewModel.Event.ShareFiles -> {
                    when (shareHandler(
                        ShareContent(
                            filePaths = event.paths,
                            mimeTypes = event.mimeTypes,
                            subject = getString(Res.string.mages)
                        )
                    )) {
                        ShareOutcome.Shared -> Unit
                        ShareOutcome.Copied -> snackbarManager.show(copiedLabel)
                        ShareOutcome.Failed -> snackbarManager.showError(shareFailedLabel)
                    }
                }
                is MediaGalleryViewModel.Event.OpenForwardPicker -> {
                    onForward(event.events)
                }
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            if (state.isSelectionMode) {
                SelectionTopBar(
                    selectedCount = state.selectedCount,
                    onClearSelection = viewModel::clearSelection,
                    onSelectAll = { viewModel.selectAll(selectedTab) }
                )
            } else {
                TopAppBar(
                    colors = screenAppBarColors(),
                    title = { Text(stringResource(Res.string.media_files)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(Res.drawable.ic_arrow_back), contentDescription = stringResource(Res.string.back))
                        }
                    }
                )
            }
        },
        bottomBar = {
            AnimatedVisibility(
                visible = state.isSelectionMode,
                enter = if (reduceMotion) fadeIn() else slideInVertically(initialOffsetY = { it }),
                exit = if (reduceMotion) fadeOut() else slideOutVertically(targetOffsetY = { it })
            ) {
                SelectionBottomBar(
                    onShare = viewModel::shareSelected,
                    onForward = viewModel::forwardSelected,
                    onDownload = viewModel::downloadSelected
                )
            }
        },
        snackbarHost = { snackbarManager.snackbarHost() }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenContentSurface(padding)
        ) {
            SecondaryTabRow(
                selectedTabIndex = selectedTab.ordinal,
                containerColor = Color.Transparent,
                divider = {},
                indicator = {
                    TabRowDefaults.SecondaryIndicator(
                        modifier = Modifier
                            .tabIndicatorOffset(selectedTab.ordinal)
                            .padding(horizontal = ScreenContentRadius)
                    )
                }
            ) {
                MediaTab.entries.forEach { tab ->
                    val count = when (tab) {
                        MediaTab.Images -> state.images.size
                        MediaTab.Videos -> state.videos.size
                        MediaTab.Files -> state.files.size
                        MediaTab.Links -> state.links.size
                    }
                    Tab(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        text = { Text(stringResource(Res.string.media_tab_count, tab.name, count)) }
                    )
                }
            }

            AnimatedVisibility(
                visible = !state.isLoading && state.previewsBlocked && selectedTab.showsThumbnails()
            ) {
                BlockedPreviewsBanner(onLoad = viewModel::loadBlockedPreviews)
            }

            when {
                state.isLoading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        LoadingIndicator()
                    }
                }
                else -> {
                    when (selectedTab) {
                        MediaTab.Images -> MediaGrid(
                            items = state.images,
                            thumbnails = state.thumbnails,
                            selectedIds = state.selectedIds,
                            isSelectionMode = state.isSelectionMode,
                            isPaginating = state.showFooterLoader,
                            hitStart = state.hitStart,
                            autoPagination = state.autoPagination,
                            onLoadMore = viewModel::loadMore,
                            onItemClick = { event ->
                                if (state.isSelectionMode) {
                                    viewModel.toggleSelection(event.eventId)
                                } else {
                                    openedImageKey = event.itemId
                                }
                            },
                            onItemLongClick = { event ->
                                viewModel.enterSelectionMode(event.eventId)
                            }
                        )
                        MediaTab.Videos -> MediaGrid(
                            items = state.videos,
                            thumbnails = state.thumbnails,
                            selectedIds = state.selectedIds,
                            isSelectionMode = state.isSelectionMode,
                            isPaginating = state.showFooterLoader,
                            hitStart = state.hitStart,
                            autoPagination = state.autoPagination,
                            onLoadMore = viewModel::loadMore,
                            onItemClick = { event ->
                                if (state.isSelectionMode) {
                                    viewModel.toggleSelection(event.eventId)
                                } else {
                                    onOpenAttachment(event)
                                }
                            },
                            onItemLongClick = { event ->
                                viewModel.enterSelectionMode(event.eventId)
                            }
                        )
                        MediaTab.Files -> FilesList(
                            items = state.files,
                            selectedIds = state.selectedIds,
                            isSelectionMode = state.isSelectionMode,
                            isPaginating = state.showFooterLoader,
                            hitStart = state.hitStart,
                            autoPagination = state.autoPagination,
                            onLoadMore = viewModel::loadMore,
                            onItemClick = { event ->
                                if (state.isSelectionMode) {
                                    viewModel.toggleSelection(event.eventId)
                                } else {
                                    onOpenAttachment(event)
                                }
                            },
                            onItemLongClick = { event ->
                                viewModel.enterSelectionMode(event.eventId)
                            }
                        )
                        MediaTab.Links -> LinksList(
                            links = state.links,
                            isPaginating = state.showFooterLoader,
                            hitStart = state.hitStart,
                            autoPagination = state.autoPagination,
                            onLoadMore = viewModel::loadMore,
                            onLinkClick = { url ->
                                runCatching { uriHandler.openUri(url) }
                            }
                        )
                    }
                }
            }
        }
    }

    val openedImage = openedImageKey
    if (openedImage != null) {
        ImageViewerOverlay(
            items = viewerItems,
            startKey = openedImage,
            startIndex = viewerStartIndex.coerceAtLeast(0),
            onDismiss = { openedImageKey = null },
            loadFullMedia = { event -> service.loadImageForViewing(event) },
            onOpenMedia = { path, mime -> openExternal(path, mime) },
            onShareMedia = { path, mime ->
                scope.launch {
                    when (shareHandler(ShareContent(filePaths = listOf(path), mimeTypes = listOf(mime)))) {
                        ShareOutcome.Shared -> Unit
                        ShareOutcome.Copied -> snackbarManager.show(copiedLabel)
                        ShareOutcome.Failed -> snackbarManager.showError(shareFailedLabel)
                    }
                }
            },
            onLoadFailed = { postError(downloadFailedLabel) },
        )
    }
}

@Composable
fun SelectionTopBar(
    selectedCount: Int,
    onClearSelection: () -> Unit,
    onSelectAll: () -> Unit
) {
    TopAppBar(
        title = { Text(stringResource(Res.string.n_selected, selectedCount)) },
        navigationIcon = {
            IconButton(onClick = onClearSelection) {
                Icon(painterResource(Res.drawable.ic_close), stringResource(Res.string.clear_selection))
            }
        },
        actions = {
            IconButton(onClick = onSelectAll) {
                Icon(painterResource(Res.drawable.ic_select_all), stringResource(Res.string.select_all))
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        )
    )
}

@Composable
private fun SelectionBottomBar(
    onShare: () -> Unit,
    onForward: () -> Unit,
    onDownload: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 3.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            TextButton(onClick = onShare) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(painterResource(Res.drawable.ic_share), null)
                    Text(stringResource(Res.string.share), style = MaterialTheme.typography.labelSmall)
                }
            }
            TextButton(onClick = onForward) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(painterResource(Res.drawable.ic_forward), null)
                    Text(stringResource(Res.string.forward), style = MaterialTheme.typography.labelSmall)
                }
            }
            TextButton(onClick = onDownload) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(painterResource(Res.drawable.ic_download), null)
                    Text(stringResource(Res.string.download), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private sealed interface GalleryItem {
    data class MonthHeader(val label: String, val key: String) : GalleryItem
    data class Media(val event: MessageEvent) : GalleryItem
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaGrid(
    items: List<MessageEvent>,
    thumbnails: Map<String, String>,
    selectedIds: Set<String>,
    isSelectionMode: Boolean,
    isPaginating: Boolean,
    hitStart: Boolean,
    autoPagination: Boolean,
    onLoadMore: () -> Unit,
    onItemClick: (MessageEvent) -> Unit,
    onItemLongClick: (MessageEvent) -> Unit
) {
    val gridState = rememberLazyGridState()

    // Group items by month (newest first)
    val galleryItems = remember(items) {
        buildGalleryItems(items.sortedByDescending { it.timestampMs })
    }

    val shouldPaginate by remember(hitStart, isPaginating) {
        derivedStateOf {
            val layoutInfo = gridState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val total = layoutInfo.totalItemsCount
            !hitStart && !isPaginating && total > 0 && lastVisible >= total - 8
        }
    }

    // Chains across sessions while the list stays near its end: the session
    // state alone only gives one false->true edge, which a short list never leaves.
    var lastAutoLoadCount by remember { mutableStateOf(-1) }
    LaunchedEffect(shouldPaginate, autoPagination, isPaginating) {
        if (!autoPagination || !shouldPaginate || isPaginating) return@LaunchedEffect
        if (galleryItems.size == lastAutoLoadCount) return@LaunchedEffect
        lastAutoLoadCount = galleryItems.size
        onLoadMore()
    }

    // One auto load when the tab starts empty; the footer takes over after it.
    var autoLoadedEmpty by remember { mutableStateOf(false) }
    LaunchedEffect(galleryItems.isEmpty(), hitStart, isPaginating) {
        if (autoPagination && !autoLoadedEmpty && galleryItems.isEmpty() && !hitStart && !isPaginating) {
            autoLoadedEmpty = true
            onLoadMore()
        }
    }

    if (galleryItems.isEmpty()) {
        if (!hitStart && isPaginating) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                LoadingIndicator()
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    EmptyTabContent(icon = painterResource(Res.drawable.ic_image), text = stringResource(Res.string.no_media_found))
                }
                if (!hitStart) {
                    LoadMoreButton(isLoading = false, onClick = onLoadMore)
                }
            }
        }
        return
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(minSize = 110.dp),
        contentPadding = PaddingValues(Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        galleryItems.forEach { item ->
            when (item) {
                is GalleryItem.MonthHeader -> {
                    item(
                        key = item.key,
                        span = { GridItemSpan(maxLineSpan) }
                    ) {
                        MonthHeaderRow(label = item.label)
                    }
                }

                is GalleryItem.Media -> {
                    item(key = item.event.eventId) {
                        MediaGridItem(
                            event = item.event,
                            thumbPath = thumbnails[item.event.eventId],
                            isSelected = item.event.eventId in selectedIds,
                            isSelectionMode = isSelectionMode,
                            onClick = { onItemClick(item.event) },
                            onLongClick = { onItemLongClick(item.event) }
                        )
                    }
                }
            }
        }

        // Loading indicator at bottom (full width)
        if (isPaginating) {
            item(
                key = "loading",
                span = { GridItemSpan(maxLineSpan) }
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Spacing.lg),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator(
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        } else if (!hitStart) {
            item(
                key = "load_more",
                span = { GridItemSpan(maxLineSpan) }
            ) {
                LoadMoreButton(isLoading = false, onClick = onLoadMore)
            }
        }
    }
}

private fun buildGalleryItems(sortedEvents: List<MessageEvent>): List<GalleryItem> {
    if (sortedEvents.isEmpty()) return emptyList()

    return buildList {
        var currentMonth: String? = null

        for (event in sortedEvents) {
            val monthLabel = monthYearLabel(event.timestampMs)

            if (monthLabel != currentMonth) {
                currentMonth = monthLabel
                add(GalleryItem.MonthHeader(label = monthLabel, key = "header_$monthLabel"))
            }
            add(GalleryItem.Media(event))
        }
    }
}

@Composable
private fun MonthHeaderRow(label: String) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.sm)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridItem(
    event: MessageEvent,
    thumbPath: String?,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val blurhashImage = rememberBlurHashImage(event.attachment?.blurhash)
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(MaterialTheme.shapes.extraSmall)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .secondaryClick(onLongClick)
    ) {
        // Thumbnail or placeholder
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .blurHashBackground(blurhashImage)
            ) {
                if (thumbPath != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalPlatformContext.current)
                            .data(thumbPath)
                            .crossfade(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (blurhashImage == null) {
                    Icon(
                        painter = if (event.attachment?.kind == AttachmentKind.Video)
                            painterResource(Res.drawable.ic_video_file) else painterResource(Res.drawable.ic_image),
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Video indicator
        if (event.attachment?.kind == AttachmentKind.Video) {
            Surface(
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_play_arrow_filled),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Duration badge
            event.attachment!!.durationMs?.let { ms ->
                Surface(
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    shape = MaterialTheme.shapes.extraSmall,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                ) {
                    Text(
                        text = formatDuration(ms),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }

        // Selection overlay
        AnimatedVisibility(
            visible = isSelectionMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
        ) {
            Surface(
                color = if (isSelected)
                    MaterialTheme.colorScheme.primary
                else
                    MaterialTheme.colorScheme.surfaceContainerLow,
                shape = CircleShape,
                shadowElevation = 2.dp,
                modifier = Modifier.size(24.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isSelected) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_check),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // Selection tint overlay
        if (isSelected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.primaryContainer)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FilesList(
    items: List<MessageEvent>,
    selectedIds: Set<String>,
    isSelectionMode: Boolean,
    isPaginating: Boolean,
    hitStart: Boolean,
    autoPagination: Boolean,
    onLoadMore: () -> Unit,
    onItemClick: (MessageEvent) -> Unit,
    onItemLongClick: (MessageEvent) -> Unit
) {
    val listState = rememberLazyListState()

    val shouldPaginate by remember(hitStart, isPaginating) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val total = layoutInfo.totalItemsCount
            !hitStart && !isPaginating && total > 0 && lastVisible >= total - 8
        }
    }

    // Chains across sessions while the list stays near its end: the session
    // state alone only gives one false->true edge, which a short list never leaves.
    var lastAutoLoadCount by remember { mutableStateOf(-1) }
    LaunchedEffect(shouldPaginate, autoPagination, isPaginating) {
        if (!autoPagination || !shouldPaginate || isPaginating) return@LaunchedEffect
        if (items.size == lastAutoLoadCount) return@LaunchedEffect
        lastAutoLoadCount = items.size
        onLoadMore()
    }

    // One auto load when the tab starts empty; the footer takes over after it.
    var autoLoadedEmpty by remember { mutableStateOf(false) }
    LaunchedEffect(items.isEmpty(), hitStart, isPaginating) {
        if (autoPagination && !autoLoadedEmpty && items.isEmpty() && !hitStart && !isPaginating) {
            autoLoadedEmpty = true
            onLoadMore()
        }
    }

    if (items.isEmpty()) {
        if (!hitStart && isPaginating) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularWavyProgressIndicator()
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    EmptyTabContent(icon = painterResource(Res.drawable.ic_folder), text = stringResource(Res.string.no_files_found))
                }
                if (!hitStart) {
                    LoadMoreButton(isLoading = false, onClick = onLoadMore)
                }
            }
        }
        return
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        items(items.reversed(), key = { it.eventId }) { event ->
            val isSelected = event.eventId in selectedIds

            FileListItem(
                event = event,
                isSelected = isSelected,
                isSelectionMode = isSelectionMode,
                onClick = { onItemClick(event) },
                onLongClick = { onItemLongClick(event) }
            )
        }

        if (isPaginating) {
            item(key = "loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Spacing.lg),
                    contentAlignment = Alignment.Center
                ) {
                    CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                }
            }
        } else if (!hitStart) {
            item(key = "load_more") {
                LoadMoreButton(isLoading = false, onClick = onLoadMore)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileListItem(
    event: MessageEvent,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isSelected) Modifier.border(
                    2.dp,
                    MaterialTheme.colorScheme.primary,
                    MaterialTheme.shapes.medium
                ) else Modifier
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick
                )
                .secondaryClick(onLongClick)
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Selection checkbox
            AnimatedVisibility(visible = isSelectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = null
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_description),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = event.body.ifBlank { stringResource(Res.string.file) },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = event.sender.substringAfter('@').substringBefore(':'),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    event.attachment?.sizeBytes?.let { size ->
                        Text(
                            text = formatBytes(size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (!isSelectionMode) {
                Icon(
                    painter = painterResource(Res.drawable.ic_download),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun LinksList(
    links: List<ExtractedLink>,
    isPaginating: Boolean,
    hitStart: Boolean,
    autoPagination: Boolean,
    onLoadMore: () -> Unit,
    onLinkClick: (String) -> Unit
) {
    val listState = rememberLazyListState()

    val shouldPaginate by remember(hitStart, isPaginating) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val total = layoutInfo.totalItemsCount
            !hitStart && !isPaginating && total > 0 && lastVisible >= total - 8
        }
    }

    // Chains across sessions while the list stays near its end: the session
    // state alone only gives one false->true edge, which a short list never leaves.
    var lastAutoLoadCount by remember { mutableStateOf(-1) }
    LaunchedEffect(shouldPaginate, autoPagination, isPaginating) {
        if (!autoPagination || !shouldPaginate || isPaginating) return@LaunchedEffect
        if (links.size == lastAutoLoadCount) return@LaunchedEffect
        lastAutoLoadCount = links.size
        onLoadMore()
    }

    // One auto load when the tab starts empty; the footer takes over after it.
    var autoLoadedEmpty by remember { mutableStateOf(false) }
    LaunchedEffect(links.isEmpty(), hitStart, isPaginating) {
        if (autoPagination && !autoLoadedEmpty && links.isEmpty() && !hitStart && !isPaginating) {
            autoLoadedEmpty = true
            onLoadMore()
        }
    }

    if (links.isEmpty()) {
        if (!hitStart && isPaginating) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    EmptyTabContent(icon = painterResource(Res.drawable.ic_link), text = stringResource(Res.string.no_links_found))
                }
                if (!hitStart) {
                    LoadMoreButton(isLoading = false, onClick = onLoadMore)
                }
            }
        }
        return
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        items(links, key = { "${it.eventId}_${it.url}" }) { link ->
            LinkListItem(link = link, onClick = { onLinkClick(link.url) })
        }

        if (isPaginating) {
            item(key = "loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Spacing.lg),
                    contentAlignment = Alignment.Center
                ) {
                    CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                }
            }
        } else if (!hitStart) {
            item(key = "load_more") {
                LoadMoreButton(isLoading = false, onClick = onLoadMore)
            }
        }
    }
}

@Composable
private fun LinkListItem(
    link: ExtractedLink,
    onClick: () -> Unit
) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_link),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = link.url,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = link.sender.substringAfter('@').substringBefore(':'),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Icon(
                painter = painterResource(Res.drawable.ic_open_in_new),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}


private fun MediaTab.showsThumbnails(): Boolean =
    this == MediaTab.Images || this == MediaTab.Videos

@Composable
private fun BlockedPreviewsBanner(onLoad: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Icon(painterResource(Res.drawable.ic_visibility_off), contentDescription = null)
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(Res.string.media_previews_blocked),
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = stringResource(Res.string.media_previews_blocked_description),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            TextButton(onClick = onLoad) {
                Text(stringResource(Res.string.load_previews))
            }
        }
    }
}

@Composable
private fun EmptyTabContent(
    icon: Painter,
    text: String
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painter = icon,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

