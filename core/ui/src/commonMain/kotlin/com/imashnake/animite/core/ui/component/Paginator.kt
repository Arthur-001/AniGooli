package com.imashnake.animite.core.ui.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.imashnake.animite.core.ui.LocalPaddings
import com.imashnake.animite.core.ui.rememberDefaultPaddings
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.abs

private const val VISIBLE_PAGE_SLOTS = 5
private const val CENTER_PADDING_SLOTS = 2f
private const val INACTIVE_PAGE_ALPHA = 0.5f
private const val SHORTEN_PAGE_DIGITS = 2
private val MAX_PAGE_ITEM_SIZE = 56.dp
private val PAGE_BUTTON_ICON_SIZE = 24.dp
private val PAGE_OUTLINE_BORDER_WIDTH = 2.dp

/**
 * Horizontal page selector supporting arrow navigation, tapping any visible page number,
 * and dragging/swiping left or right across page numbers with snap-to-center behavior.
 */
@Composable
fun Paginator(
    page: Int?,
    pageRange: IntRange,
    onPageChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    hasNextPage: Boolean? = null,
) {
    if (pageRange.isEmpty()) {
        return
    }
    val effectiveLastPage = if (hasNextPage == false && page != null) {
        minOf(pageRange.last, page)
    } else {
        pageRange.last
    }
    val effectiveRange = pageRange.first..maxOf(pageRange.first, effectiveLastPage)
    val itemCount = effectiveRange.count()
    val initialIndex = ((page ?: effectiveRange.first) - effectiveRange.first)
        .coerceIn(0, (itemCount - 1).coerceAtLeast(0))

    val paginatorState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex)
    val haptic = LocalHapticFeedback.current
    var isUserDragPending by remember { mutableStateOf(false) }

    PaginatorScrollSync(
        paginatorState = paginatorState,
        page = page,
        effectiveRange = effectiveRange,
        isUserDragPending = isUserDragPending,
        onUserDragStarted = { isUserDragPending = true },
        onUserDragSettled = { snappedPage ->
            isUserDragPending = false
            if (snappedPage != null && snappedPage != page) {
                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                onPageChanged(snappedPage)
            }
        },
    )

    val selectPage: (Int) -> Unit = { targetPage ->
        isUserDragPending = false
        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
        onPageChanged(targetPage)
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
    ) {
        PaginatorNumberRow(
            paginatorState = paginatorState,
            page = page,
            effectiveRange = effectiveRange,
            onSelectPage = selectPage,
        )

        PaginatorArrowButton(
            enabled = (page ?: 0) > effectiveRange.first,
            icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
            alignment = Alignment.CenterStart,
            onClick = {
                selectPage(((page ?: effectiveRange.first) - 1).coerceAtLeast(effectiveRange.first))
            },
        )
        PaginatorArrowButton(
            enabled = (page ?: 0) < effectiveRange.last && (hasNextPage ?: true),
            icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            alignment = Alignment.CenterEnd,
            onClick = {
                selectPage(((page ?: effectiveRange.first) + 1).coerceAtMost(effectiveRange.last))
            },
        )
    }
}

@Composable
private fun PaginatorScrollSync(
    paginatorState: LazyListState,
    page: Int?,
    effectiveRange: IntRange,
    isUserDragPending: Boolean,
    onUserDragStarted: () -> Unit,
    onUserDragSettled: (Int?) -> Unit,
) {
    val latestDragPending by rememberUpdatedState(isUserDragPending)
    val latestOnDragSettled by rememberUpdatedState(onUserDragSettled)

    LaunchedEffect(paginatorState) {
        paginatorState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                onUserDragStarted()
            }
        }
    }

    LaunchedEffect(paginatorState, effectiveRange) {
        snapshotFlow { paginatorState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { isScrolling ->
                if (!isScrolling && latestDragPending) {
                    latestOnDragSettled(findCenteredPage(paginatorState, effectiveRange))
                }
            }
    }

    LaunchedEffect(page, effectiveRange) {
        page?.let { target ->
            val maxIndex = (effectiveRange.count() - 1).coerceAtLeast(0)
            val targetIndex = (target - effectiveRange.first).coerceIn(0, maxIndex)
            if (!paginatorState.isScrollInProgress && !latestDragPending) {
                paginatorState.animateScrollToItem(targetIndex)
            }
        }
    }
}

@Composable
private fun PaginatorNumberRow(
    paginatorState: LazyListState,
    page: Int?,
    effectiveRange: IntRange,
    onSelectPage: (Int) -> Unit,
) {
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = paginatorState)
    val centeredPage by remember(effectiveRange) {
        derivedStateOf { findCenteredPage(paginatorState, effectiveRange) }
    }
    val screenDpSize = LocalWindowInfo.current.containerDpSize
    val pageItemSize = if (screenDpSize.width > MAX_PAGE_ITEM_SIZE * VISIBLE_PAGE_SLOTS) {
        MAX_PAGE_ITEM_SIZE
    } else {
        screenDpSize.width / VISIBLE_PAGE_SLOTS
    }
    var shortenPage by remember { mutableStateOf(false) }
    val highlightedPage = if (paginatorState.isScrollInProgress) {
        centeredPage ?: page
    } else {
        page
    }

    Box(contentAlignment = Alignment.Center) {
        PageOutline(shortenPage)

        LazyRow(
            state = paginatorState,
            contentPadding = PaddingValues(horizontal = pageItemSize * CENTER_PADDING_SLOTS),
            flingBehavior = snapFlingBehavior,
            userScrollEnabled = true,
            modifier = Modifier.requiredWidth(pageItemSize * VISIBLE_PAGE_SLOTS),
        ) {
            items(effectiveRange.count()) { index ->
                val itemPage = effectiveRange.first + index
                PaginatorPageItem(
                    itemPage = itemPage,
                    isHighlighted = itemPage == highlightedPage,
                    isClickable = itemPage != page,
                    shortenPage = shortenPage,
                    pageItemSize = pageItemSize,
                    onVisualOverflow = { shortenPage = true },
                    onClick = { onSelectPage(itemPage) },
                )
            }
        }
    }
}

@Composable
private fun PaginatorPageItem(
    itemPage: Int,
    isHighlighted: Boolean,
    isClickable: Boolean,
    shortenPage: Boolean,
    pageItemSize: Dp,
    onVisualOverflow: () -> Unit,
    onClick: () -> Unit,
) {
    val textAlpha by animateFloatAsState(
        if (isHighlighted) 1f else INACTIVE_PAGE_ALPHA
    )
    Box(
        modifier = Modifier
            .requiredSize(pageItemSize)
            .clip(CircleShape)
            .clickable(enabled = isClickable, onClick = onClick)
    ) {
        val text = if (shortenPage) {
            "'${itemPage.toString().takeLast(SHORTEN_PAGE_DIGITS)}"
        } else {
            "$itemPage"
        }
        Text(
            text = text,
            maxLines = 1,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = textAlpha),
            onTextLayout = { result ->
                if (result.hasVisualOverflow) {
                    onVisualOverflow()
                }
            },
            modifier = Modifier.align(Alignment.Center)
        )
    }
}

@Composable
private fun BoxScope.PaginatorArrowButton(
    enabled: Boolean,
    icon: ImageVector,
    alignment: Alignment,
    onClick: () -> Unit,
) {
    Button(
        enabled = enabled,
        onClick = onClick,
        contentPadding = PaddingValues(),
        modifier = Modifier.align(alignment)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.requiredSize(PAGE_BUTTON_ICON_SIZE)
        )
    }
}

private fun findCenteredPage(
    listState: LazyListState,
    pageRange: IntRange,
): Int? {
    val layoutInfo = listState.layoutInfo
    val visibleItems = layoutInfo.visibleItemsInfo
    if (visibleItems.isEmpty()) {
        return null
    }
    val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
    val closest = visibleItems.minByOrNull { item ->
        abs((item.offset + item.size / 2) - viewportCenter)
    } ?: return null
    return (pageRange.first + closest.index).coerceIn(pageRange.first, pageRange.last)
}

@Composable
private fun PageOutline(
    shortenPage: Boolean,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.border(
            width = PAGE_OUTLINE_BORDER_WIDTH,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        // Fake page field
        Text(
            text = if (shortenPage) "000" else "0000",
            color = Color.Transparent,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(LocalPaddings.current.small)
        )
    }
}

@Preview
@Composable
fun PreviewPaginator() {
    CompositionLocalProvider(LocalPaddings provides rememberDefaultPaddings()) {
        var page by remember { mutableIntStateOf(0) }
        Paginator(
            page = page,
            pageRange = 0..3,
            onPageChanged = { page = it },
        )
    }
}
