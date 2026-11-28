package com.imashnake.animite.explore.searchbar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

private const val ENTER_DURATION_MS = 150
private const val EXIT_DURATION_MS = 220
private const val TRACK_ALPHA = 0.18f
private val LOADING_BAR_HEIGHT = 3.dp

/**
 * Consistent slim animated progress bar shown across both the Explore search page
 * and the floating search overlay while one or more search API calls are in progress.
 */
@Composable
fun SearchLoadingBar(
    isSearching: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(LOADING_BAR_HEIGHT),
    ) {
        AnimatedVisibility(
            visible = isSearching,
            enter = fadeIn(animationSpec = tween(ENTER_DURATION_MS)),
            exit = fadeOut(animationSpec = tween(EXIT_DURATION_MS)),
        ) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(LOADING_BAR_HEIGHT)
                    .clip(CircleShape),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.primary.copy(alpha = TRACK_ALPHA),
            )
        }
    }
}

/**
 * Live-updating result count label shown during and after search on both the Explore page
 * and the floating search overlay.
 */
@Composable
fun SearchResultCountBanner(
    visible: Boolean,
    isSearching: Boolean,
    resultCount: Int,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(ENTER_DURATION_MS)),
        exit = fadeOut(animationSpec = tween(EXIT_DURATION_MS)),
        modifier = modifier,
    ) {
        val noun = if (resultCount == 1) "result" else "results"
        val label = if (isSearching) {
            "Searching… $resultCount $noun found"
        } else {
            "$resultCount $noun found"
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
